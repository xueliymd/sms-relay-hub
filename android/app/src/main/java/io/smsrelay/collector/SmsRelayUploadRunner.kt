package io.smsrelay.collector

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class PlannedUploadItem(
    val payload: SmsRelayPayload,
    val broadcastElapsedNanos: Long?,
    val persistFuture: Future<Boolean>?,
    val entityRowId: Long?,
)

/** Pure batch planner: merges memory fast-path items with durable DB rows by clientMessageId. */
internal object UploadBatchPlanner {
    fun plan(
        memoryItems: List<ImmediateUploadItem>,
        pendingEntities: List<SmsRelayQueueEntity>,
        toPayload: (SmsRelayQueueEntity) -> SmsRelayPayload?,
        onInvalidEntity: (SmsRelayQueueEntity) -> Unit = {},
        limit: Int = 64,
    ): List<PlannedUploadItem> {
        val memoryById = LinkedHashMap<String, ImmediateUploadItem>()
        for (item in memoryItems) {
            val id = item.payload.clientMessageId
            val existing = memoryById[id]
            if (existing == null) {
                memoryById[id] = item
            } else {
                // Keep earliest broadcast timestamp for accurate broadcast-to-response timing.
                if (item.broadcastReceivedElapsedNanos < existing.broadcastReceivedElapsedNanos) {
                    memoryById[id] = item
                }
            }
        }

        val planned = ArrayList<PlannedUploadItem>(minOf(limit, memoryById.size + pendingEntities.size))
        val seen = HashSet<String>(planned.size)

        // Memory items first: they already carry plaintext in memory and exact broadcast timestamps.
        for ((id, item) in memoryById) {
            if (planned.size >= limit) return planned
            seen.add(id)
            planned.add(
                PlannedUploadItem(
                    payload = item.payload,
                    broadcastElapsedNanos = item.broadcastReceivedElapsedNanos,
                    persistFuture = item.persistFuture,
                    entityRowId = null,
                ),
            )
        }

        for (entity in pendingEntities) {
            if (planned.size >= limit) break
            if (!seen.add(entity.clientMessageId)) continue
            val payload = runCatching { toPayload(entity) }.getOrNull()
            if (payload == null) {
                onInvalidEntity(entity)
                continue
            }
            planned.add(
                PlannedUploadItem(
                    payload = payload,
                    broadcastElapsedNanos = null,
                    persistFuture = null,
                    entityRowId = entity.rowId,
                ),
            )
        }
        return planned
    }
}

/**
 * Unified upload runner:
 * - Serializes passes with [passLock] so memory fast-path and WorkManager never double-upload concurrently.
 * - Uploads up to 4 payloads concurrently over the shared OkHttp connection pool.
 * - Lets DB encryption/insert run in parallel with HTTP; only waits for DB persistence before marking state.
 * - Keeps durable DB rows PENDING on retryable failures and uses WorkManager + bounded fast retries.
 */
object SmsRelayUploadRunner {
    private val passLock = ReentrantLock()
    private val triggerExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "sms-relay-upload-runner").apply { isDaemon = true }
    }
    private val uploadExecutor = Executors.newFixedThreadPool(PARALLEL_UPLOADS) { task ->
        Thread(task, "sms-relay-http-upload").apply { isDaemon = true }
    }
    private val retryScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "sms-relay-fast-retry").apply { isDaemon = true }
    }
    private val completionTimeoutScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "sms-relay-broadcast-finish").apply { isDaemon = true }
    }

    private val passQueued = AtomicBoolean(false)
    private val rerunRequested = AtomicBoolean(false)
    private val consecutiveFastRetries = AtomicInteger(0)
    private val pendingCompletions = ConcurrentLinkedQueue<BroadcastCompletion>()

    private class BroadcastCompletion(val action: () -> Unit) {
        private val finished = AtomicBoolean(false)

        fun finish() {
            if (finished.compareAndSet(false, true)) {
                runCatching { action() }
            }
        }
    }

    fun trigger(context: Context) {
        triggerInternal(context.applicationContext)
    }

    fun triggerImmediate(context: Context, onComplete: (() -> Unit)? = null) {
        val appContext = context.applicationContext
        if (onComplete != null) {
            val handle = BroadcastCompletion(onComplete)
            pendingCompletions.offer(handle)
            // Android goAsync() requires finish within the broadcast window; never hold it past 8s.
            completionTimeoutScheduler.schedule(
                { handle.finish() },
                BROADCAST_FINISH_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        }
        triggerInternal(appContext)
    }

    private fun triggerInternal(appContext: Context) {
        rerunRequested.set(true)
        if (!passQueued.compareAndSet(false, true)) return
        triggerExecutor.execute {
            val powerManager = appContext.getSystemService(PowerManager::class.java)
            val wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RelaySms:uploadPass")
            try {
                wakeLock?.acquire(UPLOAD_WAKE_LOCK_TIMEOUT_MS)
                var rounds = 0
                while (rounds < MAX_ROUNDS_PER_TRIGGER) {
                    rounds += 1
                    rerunRequested.set(false)
                    val result = executePass(appContext)
                    drainCompletions()
                    when (result) {
                        RunResult.AuthBlocked -> break
                        RunResult.Retryable -> {
                            UploadScheduler.enqueue(appContext)
                            scheduleBoundedFastRetry(appContext)
                            break
                        }
                        RunResult.Success -> {
                            consecutiveFastRetries.set(0)
                            val moreInMemory = !ImmediateUploadPayloadStore.isEmpty()
                            val moreInDb = runCatching {
                                SmsRelayRuntime.repository(appContext).pendingCount() > 0
                            }.getOrDefault(false)
                            if (!rerunRequested.get() && !moreInMemory && !moreInDb) break
                        }
                    }
                }
            } finally {
                drainCompletions()
                if (wakeLock?.isHeld == true) runCatching { wakeLock.release() }
                passQueued.set(false)
                runCatching { DeviceCommandPoller.poll(appContext) }
                // Close the race where a new SMS arrives right before passQueued flips to false.
                if (rerunRequested.get() || !ImmediateUploadPayloadStore.isEmpty()) {
                    runCatching { triggerInternal(appContext) }
                }
            }
        }
    }

    private fun drainCompletions() {
        while (true) {
            val handle = pendingCompletions.poll() ?: break
            handle.finish()
        }
    }

    private fun scheduleBoundedFastRetry(context: Context) {
        val attempt = consecutiveFastRetries.getAndIncrement()
        if (attempt >= MAX_FAST_RETRIES) return
        val delayMs = FAST_RETRY_BASE_DELAY_MS * (1L shl attempt.coerceAtMost(3))
        retryScheduler.schedule(
            {
                runCatching {
                    if (RelaySwitch.isEnabled(context) && SmsRelayRuntime.config(context) != null) {
                        trigger(context)
                    }
                }
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    /** WorkManager worker entry: also drains the memory queue first when present. */
    fun runOnce(context: Context): RunResult {
        val appContext = context.applicationContext
        var result = RunResult.Success
        var rounds = 0
        do {
            result = executePass(appContext)
            rounds += 1
            if (result != RunResult.Success) break
            val pending = runCatching { SmsRelayRuntime.repository(appContext).pendingCount() }.getOrDefault(0)
            val more = pending > 0 || !ImmediateUploadPayloadStore.isEmpty()
            if (!more) break
        } while (rounds < MAX_ROUNDS_PER_WORKER)
        if (result == RunResult.Success) {
            val pending = runCatching { SmsRelayRuntime.repository(appContext).pendingCount() }.getOrDefault(0)
            if (pending > 0) return RunResult.Retryable
        }
        return result
    }

    /** SMS fast-path entry; drains both memory items and durable pending rows. */
    fun runImmediate(context: Context): RunResult = runOnce(context)

    private fun executePass(context: Context): RunResult = passLock.withLock {
        if (!RelaySwitch.isEnabled(context)) return@withLock RunResult.Success
        val config = SmsRelayRuntime.config(context) ?: return@withLock RunResult.AuthBlocked
        val repository = SmsRelayRuntime.repository(context)

        val memoryItems = ArrayList<ImmediateUploadItem>()
        while (true) {
            val item = ImmediateUploadPayloadStore.poll() ?: break
            memoryItems.add(item)
        }

        // Fast lane: brand-new memory items are dispatched straight to HTTP without first
        // querying and AES-decrypting up to 128 historical DB rows. Pending DB backlog is
        // drained immediately in the next round of triggerInternal / runOnce.
        val batch: List<PlannedUploadItem>
        if (memoryItems.isNotEmpty()) {
            batch = UploadBatchPlanner.plan(
                memoryItems = memoryItems,
                pendingEntities = emptyList(),
                toPayload = { null },
                limit = MAX_ITEMS_PER_PASS,
            )
            val plannedIds = batch.mapTo(HashSet()) { it.payload.clientMessageId }
            for (item in memoryItems) {
                if (item.payload.clientMessageId !in plannedIds) {
                    ImmediateUploadPayloadStore.requeue(item)
                }
            }
        } else {
            val pendingEntities = runCatching {
                repository.pending(MAX_ITEMS_PER_PASS * 2)
            }.getOrDefault(emptyList())
            batch = UploadBatchPlanner.plan(
                memoryItems = emptyList(),
                pendingEntities = pendingEntities,
                toPayload = { entity -> repository.toPayload(entity) },
                onInvalidEntity = { entity ->
                    runCatching { repository.markPermanentFailure(entity, "local_decryption_failed") }
                },
                limit = MAX_ITEMS_PER_PASS,
            )
        }

        if (batch.isEmpty()) return@withLock RunResult.Success

        val client = SmsRelayHttpClient()
        val completionService = ExecutorCompletionService<CompletedUpload>(uploadExecutor)
        val stopDispatch = AtomicBoolean(false)
        val remainingTasks = LinkedHashMap<Future<CompletedUpload>, PlannedUploadItem>(batch.size)
        for (work in batch) {
            val future = completionService.submit(
                    Callable {
                        if (stopDispatch.get()) return@Callable CompletedUpload(work, null, 0L, 0L, skipped = true)
                        val response = runCatching { client.post(config, work.payload) }
                        val httpMs = response.getOrNull()?.elapsedMillis ?: 0L
                        val responseAtNanos = SystemClock.elapsedRealtimeNanos()
                        val broadcastMs = if (work.broadcastElapsedNanos != null) {
                            UploadTiming.elapsedMillis(work.broadcastElapsedNanos, responseAtNanos)
                        } else {
                            0L
                        }
                        val outcome = runCatching { UploadOutcome.fromStatus(response.getOrThrow().statusCode) }
                            .getOrDefault(UploadOutcome.Retryable)
                        CompletedUpload(work, outcome, httpMs, broadcastMs, skipped = false)
                    },
            )
            remainingTasks[future] = work
        }

        var uploadedCount = 0
        var attemptedCount = 0
        var lastHttpMillis = 0L
        var lastBroadcastMillis = 0L
        var sawBroadcastItem = false
        var anyRetryable = false
        var authBlocked = false

        val deadlineAtMs = SystemClock.elapsedRealtime() + UPLOAD_PASS_DEADLINE_MS
        while (remainingTasks.isNotEmpty()) {
            val remainingMs = deadlineAtMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) break
            val doneFuture = try {
                completionService.poll(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
            if (doneFuture == null) break
            val work = remainingTasks.remove(doneFuture) ?: continue
            val completed = runCatching { doneFuture.get() }.getOrNull()
            if (completed == null) {
                requeueMemoryCopy(work)
                anyRetryable = true
                continue
            }
            if (completed.skipped || completed.outcome == null) {
                requeueMemoryCopy(work)
                continue
            }

            attemptedCount += 1
            if (completed.httpMillis > 0L) lastHttpMillis = completed.httpMillis
            if (work.broadcastElapsedNanos != null) {
                sawBroadcastItem = true
                if (completed.broadcastMillis > 0L) lastBroadcastMillis = completed.broadcastMillis
            }

            when (completed.outcome) {
                UploadOutcome.Uploaded -> {
                    // Server already confirmed receipt: never re-upload solely because local DB mark lagged.
                    markPersisted(work) { repository.markUploadedByClientMessageId(work.payload.clientMessageId) }
                    uploadedCount += 1
                    removeDuplicateMemoryCopies(work.payload.clientMessageId)
                }
                UploadOutcome.Conflict -> {
                    markPersisted(work) { repository.markConflictByClientMessageId(work.payload.clientMessageId) }
                    uploadedCount += 1
                    removeDuplicateMemoryCopies(work.payload.clientMessageId)
                }
                UploadOutcome.PermanentFailure -> {
                    markPersisted(work) {
                        repository.markPermanentFailureByClientMessageId(work.payload.clientMessageId, "request_rejected")
                    }
                    removeDuplicateMemoryCopies(work.payload.clientMessageId)
                }
                UploadOutcome.AuthBlocked -> {
                    markPersisted(work) { repository.markAuthBlockedByClientMessageId(work.payload.clientMessageId) }
                    removeDuplicateMemoryCopies(work.payload.clientMessageId)
                    authBlocked = true
                    stopDispatch.set(true)
                }
                UploadOutcome.Retryable -> {
                    // Only mark DB retry after making sure the async insert is not still mid-flight.
                    if (work.persistFuture == null) {
                        runCatching { repository.markRetryByClientMessageId(work.payload.clientMessageId) }
                    } else {
                        runCatching {
                            work.persistFuture.get(DB_PERSIST_WAIT_MS, TimeUnit.MILLISECONDS)
                            repository.markRetryByClientMessageId(work.payload.clientMessageId)
                        }
                    }
                    requeueMemoryCopy(work)
                    anyRetryable = true
                }
            }
        }

        // Cancel stragglers past the pass deadline; OkHttp aborts socket I/O on interruption.
        for ((future, work) in remainingTasks) {
            future.cancel(true)
            requeueMemoryCopy(work)
            anyRetryable = true
        }

        val statusStore = SmsRelayStatusStore(context)
        when {
            authBlocked -> statusStore.record("暂停：设备凭据已失效")
            anyRetryable -> statusStore.record("等待网络重试")
            attemptedCount > 0 -> {
                val text = if (sawBroadcastItem) {
                    "队列已同步（${uploadedCount} 条，广播到响应 ${lastBroadcastMillis}ms，HTTP ${lastHttpMillis}ms）"
                } else {
                    "队列已同步（${uploadedCount} 条，HTTP ${lastHttpMillis}ms）"
                }
                statusStore.record(text)
            }
        }

        return@withLock when {
            authBlocked -> RunResult.AuthBlocked
            anyRetryable -> RunResult.Retryable
            else -> RunResult.Success
        }
    }

    private fun markPersisted(work: PlannedUploadItem, mark: () -> Unit): Boolean {
        val future = work.persistFuture
        if (future != null) {
            val persisted = runCatching { future.get(DB_PERSIST_WAIT_MS, TimeUnit.MILLISECONDS) }
            if (persisted.isFailure) return false
        }
        // If a DB row exists (entity from pending list, or persistFuture succeeded/returned duplicate=false),
        // mark by deterministic clientMessageId. If persistFuture failed (not inserted), never mark.
        return runCatching {
            mark()
            true
        }.getOrDefault(false)
    }

    private fun requeueMemoryCopy(work: PlannedUploadItem) {
        val broadcastNanos = work.broadcastElapsedNanos ?: return
        ImmediateUploadPayloadStore.offer(work.payload, broadcastNanos, work.persistFuture)
    }

    private fun removeDuplicateMemoryCopies(clientMessageId: String) {
        while (ImmediateUploadPayloadStore.take(clientMessageId) != null) {
            // Drain duplicate copies for the same deterministic message id.
        }
    }

    private data class CompletedUpload(
        val work: PlannedUploadItem,
        val outcome: UploadOutcome?,
        val httpMillis: Long,
        val broadcastMillis: Long,
        val skipped: Boolean,
    )

    enum class RunResult { Success, Retryable, AuthBlocked }

    private const val PARALLEL_UPLOADS = 4
    private const val MAX_ITEMS_PER_PASS = 64
    private const val MAX_ROUNDS_PER_TRIGGER = 4
    private const val MAX_ROUNDS_PER_WORKER = 8
    private const val DB_PERSIST_WAIT_MS = 10_000L
    private const val BROADCAST_FINISH_TIMEOUT_MS = 8_000L
    private const val UPLOAD_PASS_DEADLINE_MS = 40_000L
    private const val FAST_RETRY_BASE_DELAY_MS = 2_000L
    private const val MAX_FAST_RETRIES = 3
    private const val UPLOAD_WAKE_LOCK_TIMEOUT_MS = 60_000L
}
