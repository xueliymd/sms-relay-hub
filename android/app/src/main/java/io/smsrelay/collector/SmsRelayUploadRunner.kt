package io.smsrelay.collector

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Callable
import java.util.concurrent.CompletionService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
                if (item.broadcastReceivedElapsedNanos < existing.broadcastReceivedElapsedNanos) {
                    memoryById[id] = item
                }
            }
        }

        val planned = ArrayList<PlannedUploadItem>(minOf(limit, memoryById.size + pendingEntities.size))
        val seen = HashSet<String>(planned.size)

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
 * Dual-lane upload engine:
 * - FAST LANE (broadcast / fresh in-memory SMS): never waits behind DB backlog decryption or slow
 *   retry passes. Dispatches straight to HTTP with a shared OkHttp connection pool. Each broadcast's
 *   goAsync() completion is finished as soon as THAT message finishes HTTP (not when the whole batch
 *   finishes), so one slow SMS never delays another SMS's response.
 * - BACKLOG LANE (durable DB pending rows / retries): serialized on its own lock, drains historical
 *   backlog with parallel HTTP without blocking the fast lane.
 * - Cross-lane duplicate guard: `inFlightIds` ensures the same clientMessageId is never POSTed twice
 *   concurrently, while distinct SMS always upload concurrently.
 */
object SmsRelayUploadRunner {
    private val backlogLock = ReentrantLock()
    private val fastTriggerExecutor = Executors.newCachedThreadPool { task ->
        Thread(task, "sms-relay-fast-dispatch").apply { isDaemon = true }
    }
    private val backlogTriggerExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "sms-relay-backlog-runner").apply { isDaemon = true }
    }
    private val backlogUploadExecutor = Executors.newFixedThreadPool(BACKLOG_UPLOAD_THREADS) { task ->
        Thread(task, "sms-relay-http-upload").apply { isDaemon = true }
    }
    private val retryScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "sms-relay-fast-retry").apply { isDaemon = true }
    }
    private val completionTimeoutScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "sms-relay-broadcast-finish").apply { isDaemon = true }
    }

    /** clientMessageId -> callbacks waiting for that specific broadcast to finish HTTP. */
    private val completionsById = ConcurrentHashMap<String, CopyOnWriteArrayList<BroadcastCompletion>>()
    private val fastItemsById = ConcurrentHashMap<String, ImmediateUploadItem>()
    private val inFlightIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val backlogQueued = AtomicBoolean(false)
    private val rerunBacklogRequested = AtomicBoolean(false)
    private val consecutiveFastRetries = AtomicInteger(0)

    private class BroadcastCompletion(val action: () -> Unit) {
        private val finished = AtomicBoolean(false)

        fun finish() {
            if (finished.compareAndSet(false, true)) {
                runCatching { action() }
            }
        }
    }

    fun trigger(context: Context) {
        triggerBacklog(context.applicationContext)
    }

    fun triggerImmediate(context: Context, clientMessageId: String? = null, onComplete: (() -> Unit)? = null) {
        val appContext = context.applicationContext
        triggerFast(appContext, clientMessageId, onComplete)
    }

    private fun triggerFast(appContext: Context, clientMessageId: String?, onComplete: (() -> Unit)?) {
        // Always attach completion callback first (handles piggyback on already in-flight sends).
        if (onComplete != null && clientMessageId != null) {
            val handle = BroadcastCompletion(onComplete)
            completionsById.computeIfAbsent(clientMessageId) { CopyOnWriteArrayList() }.add(handle)
            completionTimeoutScheduler.schedule({ runCatching { handle.finish() } }, BROADCAST_FINISH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }

        // Atomically claim this exact message id BEFORE removing it from any queue/map.
        val claimKey = clientMessageId ?: "__poll_${'$'}{System.nanoTime()}"
        if (!inFlightIds.add(claimKey)) {
            // Already in flight: completion callback is attached and will fire when that send finishes.
            if (clientMessageId == null) {
                // Unspecified drain trigger (e.g. retry): run backlog to cover both DB and stray memory.
                triggerBacklog(appContext)
            }
            return
        }

        val item: ImmediateUploadItem? = if (clientMessageId != null) {
            val found = ImmediateUploadPayloadStore.take(clientMessageId) ?: fastItemsById.remove(clientMessageId)
            found
        } else {
            ImmediateUploadPayloadStore.poll()
        }

        if (item == null) {
            inFlightIds.remove(claimKey)
            if (clientMessageId != null && onComplete != null) {
                // Item was already drained by an earlier non-broadcast trigger (e.g. service restart).
                // Delegate to backlog drain so the persisted row gets uploaded; callback will finish via fallback timer.
                triggerBacklog(appContext)
            } else {
                triggerBacklog(appContext)
            }
            return
        }

        val targetId = item.payload.clientMessageId
        // If claimKey differs from targetId (unspecified poll), ensure targetId is also claimed.
        if (targetId != claimKey) {
            if (!inFlightIds.add(targetId)) {
                inFlightIds.remove(claimKey)
                ImmediateUploadPayloadStore.requeue(item)
                if (clientMessageId != null) finishCompletionsFor(clientMessageId)
                return
            }
        }

        fastItemsById[targetId] = item
        fastTriggerExecutor.execute {
            try {
                runSingleFastItem(appContext, item)
            } finally {
                fastItemsById.remove(targetId)
                inFlightIds.remove(targetId)
                if (claimKey != targetId) inFlightIds.remove(claimKey)
                // Drain any further queued memory items immediately.
                if (!ImmediateUploadPayloadStore.isEmpty()) {
                    runCatching { triggerFast(appContext, null, null) }
                }
            }
        }
    }

    private fun runSingleFastItem(appContext: Context, item: ImmediateUploadItem) {
        val powerManager = appContext.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RelaySms:fastSms")
        try {
            wakeLock?.acquire(30_000L)
            val repository = SmsRelayRuntime.repository(appContext)
            val config = SmsRelayRuntime.config(appContext)
            if (config == null || !RelaySwitch.isEnabled(appContext)) {
                runCatching { item.persistFuture?.get(DB_PERSIST_WAIT_MS, TimeUnit.MILLISECONDS) }
                return
            }

            // Upload over HTTP immediately — do NOT block on DB insert before starting the network request.
            val client = SmsRelayHttpClient()
            val response = runCatching { client.post(config, item.payload) }
            val httpMs = response.getOrNull()?.elapsedMillis ?: 0L
            val responseAtNanos = SystemClock.elapsedRealtimeNanos()
            val broadcastMs = if (item.broadcastReceivedElapsedNanos > 0L) {
                UploadTiming.elapsedMillis(item.broadcastReceivedElapsedNanos, responseAtNanos)
            } else {
                0L
            }

            // Only touch local DB after HTTP responded (keeps local mark consistent without delaying first byte).
            // "Settled" means Future completed without throwing (the DB row now exists in relay_queue),
            // NOT its Boolean return value (room INSERT IGNORE returns false when row already existed!).
            var settled = item.persistFuture == null
            for (attempt in 1..3) {
                if (settled) break
                val future = item.persistFuture
                settled = try {
                    future?.get(DB_PERSIST_WAIT_MS, TimeUnit.MILLISECONDS)
                    true
                } catch (_: Exception) {
                    false
                }
                if (!settled && attempt < 3) Thread.sleep(150L)
            }

            val statusCode = response.getOrNull()?.statusCode
            val outcome = if (statusCode != null) {
                runCatching { UploadOutcome.fromStatus(statusCode) }.getOrDefault(UploadOutcome.Retryable)
            } else {
                UploadOutcome.Retryable
            }

            when (outcome) {
                UploadOutcome.Uploaded, UploadOutcome.Conflict -> {
                    if (settled) runCatching { repository.markUploadedByClientMessageId(item.payload.clientMessageId) }
                    SmsRelayStatusStore(appContext).record(
                        if (item.broadcastReceivedElapsedNanos > 0L) {
                            "已实时上报（广播到响应 ${broadcastMs}ms，HTTP ${httpMs}ms）"
                        } else {
                            "补漏通道已实时上报（HTTP ${httpMs}ms）"
                        },
                    )
                }
                UploadOutcome.PermanentFailure -> {
                    if (settled) {
                        runCatching {
                            repository.markPermanentFailureByClientMessageId(
                                item.payload.clientMessageId, "request_rejected",
                            )
                        }
                    }
                    SmsRelayStatusStore(appContext).record("平台拒收（HTTP $statusCode）")
                }
                UploadOutcome.AuthBlocked -> {
                    if (settled) runCatching { repository.markAuthBlockedByClientMessageId(item.payload.clientMessageId) }
                    SmsRelayStatusStore(appContext).record("暂停：设备凭据已失效")
                }
                UploadOutcome.Retryable -> {
                    // Always keep a durable retry path: if DB insert didn't land yet, insert synchronously now.
                    if (!settled) {
                        runCatching { repository.enqueue(item.payload) }
                    }
                    // Mark PENDING retry only if current state is PENDING (never resurrect AUTH_BLOCKED/PERMANENT_FAILURE rows).
                    runCatching { repository.markRetryIfPending(item.payload.clientMessageId) }
                    SmsRelayStatusStore(appContext).record("网络暂不可用，已入本地队列自动重试")
                    triggerBacklog(appContext)
                    scheduleBoundedFastRetry(appContext)
                }
            }
        } catch (_: Exception) {
            // Unexpected failure: make sure payload is persisted so it cannot vanish from memory.
            runCatching { SmsRelayRuntime.repository(appContext).enqueue(item.payload) }
            runCatching { triggerBacklog(appContext) }
        } finally {
            if (wakeLock?.isHeld == true) runCatching { wakeLock.release() }
            finishCompletionsFor(item.payload.clientMessageId)
        }
    }

    private fun finishCompletionsFor(clientMessageId: String) {
        val list = completionsById.remove(clientMessageId) ?: return
        for (handle in list) handle.finish()
    }

    private fun triggerBacklog(appContext: Context) {
        rerunBacklogRequested.set(true)
        if (!backlogQueued.compareAndSet(false, true)) return
        backlogTriggerExecutor.execute {
            val powerManager = appContext.getSystemService(PowerManager::class.java)
            val wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RelaySms:backlogPass")
            try {
                wakeLock?.acquire(UPLOAD_WAKE_LOCK_TIMEOUT_MS)
                var rounds = 0
                while (rounds < MAX_ROUNDS_PER_TRIGGER) {
                    rounds += 1
                    rerunBacklogRequested.set(false)
                    val result = executeBacklogPass(appContext)
                    when (result) {
                        RunResult.AuthBlocked -> break
                        RunResult.Retryable -> {
                            UploadScheduler.enqueue(appContext)
                            scheduleBoundedFastRetry(appContext)
                            break
                        }
                        RunResult.Success -> {
                            consecutiveFastRetries.set(0)
                            val moreInDb = runCatching {
                                SmsRelayRuntime.repository(appContext).pendingCount() > 0
                            }.getOrDefault(false)
                            if (!rerunBacklogRequested.get() && !moreInDb) break
                        }
                    }
                }
            } finally {
                if (wakeLock?.isHeld == true) runCatching { wakeLock.release() }
                backlogQueued.set(false)
                runCatching { DeviceCommandPoller.poll(appContext) }
                if (rerunBacklogRequested.get()) {
                    runCatching { triggerBacklog(appContext) }
                }
            }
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

    fun runOnce(context: Context): RunResult {
        val appContext = context.applicationContext
        // Drain a BOUNDED snapshot of memory items (never while(true) — avoids infinite loop on failing items).
        val drained = ArrayList<ImmediateUploadItem>()
        var guard = 0
        while (guard < MAX_ITEMS_PER_PASS) {
            val stray = ImmediateUploadPayloadStore.poll() ?: break
            guard++
            if (!inFlightIds.add(stray.payload.clientMessageId)) continue
            try {
                runSingleFastItem(appContext, stray)
            } finally {
                inFlightIds.remove(stray.payload.clientMessageId)
                finishCompletionsFor(stray.payload.clientMessageId)
            }
        }
        var result: RunResult = RunResult.Success
        var rounds = 0
        do {
            result = executeBacklogPass(appContext)
            rounds += 1
            if (result != RunResult.Success) break
            val pending = runCatching { SmsRelayRuntime.repository(appContext).pendingCount() }.getOrDefault(0)
            if (pending <= 0) break
        } while (rounds < MAX_ROUNDS_PER_WORKER)
        if (result == RunResult.Success) {
            val pending = runCatching { SmsRelayRuntime.repository(appContext).pendingCount() }.getOrDefault(0)
            if (pending > 0) return RunResult.Retryable
        }
        return result
    }

    fun runImmediate(context: Context): RunResult = runOnce(context)

    private fun executeBacklogPass(context: Context): RunResult = backlogLock.withLock {
        if (!RelaySwitch.isEnabled(context)) return@withLock RunResult.Success
        val config = SmsRelayRuntime.config(context) ?: return@withLock RunResult.AuthBlocked
        val repository = SmsRelayRuntime.repository(context)

        val candidates = runCatching {
            repository.pending(MAX_ITEMS_PER_PASS * 2)
        }.getOrDefault(emptyList()).filter { it.clientMessageId !in inFlightIds }
        val toRun = candidates.take(MAX_ITEMS_PER_PASS)
        if (toRun.isEmpty()) return@withLock RunResult.Success

        val batch = UploadBatchPlanner.plan(
            memoryItems = emptyList(),
            pendingEntities = toRun,
            toPayload = { entity -> repository.toPayload(entity) },
            onInvalidEntity = { entity ->
                runCatching { repository.markPermanentFailure(entity, "local_decryption_failed") }
            },
            limit = MAX_ITEMS_PER_PASS,
        )
        if (batch.isEmpty()) return@withLock RunResult.Success

        val client = SmsRelayHttpClient()
        val completionService: CompletionService<CompletedUpload> = ExecutorCompletionService(backlogUploadExecutor)
        val remainingTasks = LinkedHashMap<Future<CompletedUpload>, PlannedUploadItem>(batch.size)
        for (work in batch) {
            if (!inFlightIds.add(work.payload.clientMessageId)) continue
            val future = completionService.submit(
                Callable {
                    val response = runCatching { client.post(config, work.payload) }
                    val httpMs = response.getOrNull()?.elapsedMillis ?: 0L
                    val outcome = runCatching { UploadOutcome.fromStatus(response.getOrThrow().statusCode) }
                        .getOrDefault(UploadOutcome.Retryable)
                    CompletedUpload(work, outcome, httpMs)
                },
            )
            remainingTasks[future] = work
        }
        if (remainingTasks.isEmpty()) return@withLock RunResult.Success

        var uploadedCount = 0
        var lastHttpMillis = 0L
        var anyRetryable = false
        var authBlocked = false
        val deadlineAtMs = SystemClock.elapsedRealtime() + BACKLOG_PASS_DEADLINE_MS

        taskLoop@ while (remainingTasks.isNotEmpty()) {
            val remainingMs = deadlineAtMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) break
            val doneFuture = try {
                completionService.poll(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } ?: break
            val work = remainingTasks.remove(doneFuture) ?: continue
            inFlightIds.remove(work.payload.clientMessageId)
            val completed = runCatching { doneFuture.get() }.getOrNull()
            if (completed?.outcome == null) {
                anyRetryable = true
                continue
            }
            if (completed.httpMillis > 0L) lastHttpMillis = completed.httpMillis
            when (completed.outcome) {
                UploadOutcome.Uploaded, UploadOutcome.Conflict -> {
                    runCatching { repository.markUploadedByClientMessageId(work.payload.clientMessageId) }
                    uploadedCount += 1
                }
                UploadOutcome.PermanentFailure -> {
                    runCatching {
                        repository.markPermanentFailureByClientMessageId(work.payload.clientMessageId, "request_rejected")
                    }
                }
                UploadOutcome.AuthBlocked -> {
                    runCatching { repository.markAuthBlockedByClientMessageId(work.payload.clientMessageId) }
                    authBlocked = true
                    break@taskLoop
                }
                UploadOutcome.Retryable -> {
                    runCatching { repository.markRetryByClientMessageId(work.payload.clientMessageId) }
                    anyRetryable = true
                }
            }
        }

        for ((future, work) in remainingTasks) {
            future.cancel(true)
            inFlightIds.remove(work.payload.clientMessageId)
            anyRetryable = true
        }

        val statusStore = SmsRelayStatusStore(context)
        when {
            authBlocked -> statusStore.record("暂停：设备凭据已失效")
            anyRetryable -> statusStore.record("部分历史短信等待网络重试")
            uploadedCount > 0 -> statusStore.record("补传完成（${uploadedCount} 条，HTTP ${lastHttpMillis}ms）")
        }

        when {
            authBlocked -> RunResult.AuthBlocked
            anyRetryable -> RunResult.Retryable
            else -> RunResult.Success
        }
    }

    private data class CompletedUpload(
        val work: PlannedUploadItem,
        val outcome: UploadOutcome?,
        val httpMillis: Long,
    )

    enum class RunResult { Success, Retryable, AuthBlocked }

    private const val FAST_UPLOAD_THREADS = 8
    private const val BACKLOG_UPLOAD_THREADS = 4
    private const val MAX_ITEMS_PER_PASS = 64
    private const val MAX_ROUNDS_PER_TRIGGER = 4
    private const val MAX_ROUNDS_PER_WORKER = 8
    private const val DB_PERSIST_WAIT_MS = 3_000L
    private const val BROADCAST_FINISH_TIMEOUT_MS = 7_000L
    private const val BACKLOG_PASS_DEADLINE_MS = 35_000L
    private const val FAST_RETRY_BASE_DELAY_MS = 2_000L
    private const val MAX_FAST_RETRIES = 3
    private const val UPLOAD_WAKE_LOCK_TIMEOUT_MS = 45_000L
}
