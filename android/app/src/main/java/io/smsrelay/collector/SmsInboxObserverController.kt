package io.smsrelay.collector

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Telephony
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Third ingestion channel: watches content://sms/inbox for messages written to the system SMS
 * provider without an SMS_RECEIVED broadcast.
 *
 * Safety rules:
 * - First registration initializes the cursor to MAX(_id): never backfills pre-existing SMS.
 * - Rows with carrier timestamp older than 10 minutes are skipped (blocks backup-restore floods).
 * - Advances and commits last_row_id before upload, so failures never spin on one row.
 * - Shares SmsCrossChannelDeduplicator with broadcast & notification paths so SMS is not doubled.
 */
object SmsInboxObserverController {
    private const val PREFS = "sms_inbox_observer_state"
    private const val KEY_INITIALIZED = "cursor_initialized"
    private const val KEY_LAST_ROW_ID = "last_row_id"
    private const val DEBOUNCE_MS = 700L
    private const val PERIODIC_MS = 15_000L
    private const val MAX_AGE_MS = 10 * 60_000L
    private const val FUTURE_TOLERANCE_MS = 5 * 60_000L
    private const val MAX_ROWS_PER_POLL = 50

    private val lock = Any()
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var observer: ContentObserver? = null

    @Volatile
    private var registered: Boolean = false

    @Volatile
    private var appContextHolder: Context? = null

    private val pollRunnable = Runnable { runCatching { pollNowInternal() } }
    private val periodicRunnable = object : Runnable {
        override fun run() {
            runCatching { pollNowInternal() }
            val h = handler ?: return
            if (registered) h.postDelayed(this, PERIODIC_MS)
        }
    }

    fun isRegistered(): Boolean = registered

    fun ensureStarted(context: Context) {
        val appContext = context.applicationContext
        if (SmsIntakeMode.isNotificationMode(appContext) ||
            !RcsFallbackSettings.isDbObserverEnabled(appContext) ||
            !hasReadSms(appContext)
        ) {
            stop(appContext)
            return
        }
        synchronized(lock) {
            if (registered) return
            val thread = handlerThread ?: HandlerThread("sms-inbox-observer").apply {
                isDaemon = true
                start()
            }.also { handlerThread = it }
            val h = handler ?: Handler(thread.looper).also { handler = it }
            val obs = object : ContentObserver(h) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    h.removeCallbacks(pollRunnable)
                    h.postDelayed(pollRunnable, DEBOUNCE_MS)
                }
            }
            val initialized = initCursorIfNeeded(appContext, h)
            if (!initialized) return
            val ok = runCatching {
                appContext.contentResolver.registerContentObserver(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    true,
                    obs,
                )
                true
            }.getOrDefault(false)
            if (!ok) return
            appContextHolder = appContext
            observer = obs
            registered = true
            h.removeCallbacks(periodicRunnable)
            h.postDelayed(periodicRunnable, PERIODIC_MS)
        }
    }

    fun stop(context: Context) {
        synchronized(lock) {
            val obs = observer
            if (obs != null) {
                runCatching { context.applicationContext.contentResolver.unregisterContentObserver(obs) }
            }
            observer = null
            registered = false
            appContextHolder = null
            handler?.removeCallbacks(pollRunnable)
            handler?.removeCallbacks(periodicRunnable)
        }
    }

    fun refresh(context: Context) {
        val appContext = context.applicationContext
        if (!registered) {
            ensureStarted(appContext)
        } else if (SmsIntakeMode.isNotificationMode(appContext) ||
            !RcsFallbackSettings.isDbObserverEnabled(appContext) ||
            !hasReadSms(appContext)
        ) {
            stop(appContext)
        } else {
            handler?.removeCallbacks(pollRunnable)
            handler?.post(pollRunnable)
        }
    }

    private fun hasReadSms(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun initCursorIfNeeded(context: Context, handler: Handler): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_INITIALIZED, false)) return true
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val latch = CountDownLatch(1)
            val ok = booleanArrayOf(false)
            handler.post {
                ok[0] = runCatching { initializeCursorFromDb(context, prefs) }.getOrDefault(false)
                latch.countDown()
            }
            return runCatching {
                latch.await(3, TimeUnit.SECONDS)
                ok[0]
            }.getOrDefault(false)
        }
        return runCatching { initializeCursorFromDb(context, prefs) }.getOrDefault(false)
    }

    private fun initializeCursorFromDb(context: Context, prefs: SharedPreferences): Boolean {
        var maxId = 0L
        for (sort in listOf("_id DESC LIMIT 1", "_id DESC")) {
            val cursor = runCatching {
                context.contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf("_id"),
                    null,
                    null,
                    sort,
                )
            }.getOrNull() ?: continue
            cursor.use {
                if (it.moveToFirst() && it.columnCount > 0) maxId = it.getLong(0)
            }
            break
        }
        return prefs.edit()
            .putBoolean(KEY_INITIALIZED, true)
            .putLong(KEY_LAST_ROW_ID, maxId)
            .commit()
    }

    private fun pollNowInternal() {
        val appContext = appContextHolder ?: return
        if (!registered || SmsIntakeMode.isNotificationMode(appContext) ||
            !RcsFallbackSettings.isDbObserverEnabled(appContext) || !hasReadSms(appContext)
        ) {
            return
        }
        val platformConfigured = SmsRelayRuntime.config(appContext) != null
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastId = prefs.getLong(KEY_LAST_ROW_ID, 0L)
        var highestSeen = lastId
        val rows = ArrayList<InboxRow>()
        val cursor = runCatching {
            appContext.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                null,
                "_id > ?",
                arrayOf(lastId.toString()),
                "_id ASC",
            )
        }.getOrNull() ?: return

        cursor.use { c ->
            val idIdx = c.getColumnIndex("_id")
            val addressIdx = c.getColumnIndex("address")
            val bodyIdx = c.getColumnIndex("body")
            val dateIdx = c.getColumnIndex("date")
            val subIdx = c.getColumnIndex("sub_id")
            if (idIdx < 0 || bodyIdx < 0 || dateIdx < 0) return
            while (c.moveToNext() && rows.size < MAX_ROWS_PER_POLL) {
                val id = c.getLong(idIdx)
                if (id > highestSeen) highestSeen = id
                val body = if (!c.isNull(bodyIdx)) c.getString(bodyIdx) else ""
                val address = if (addressIdx >= 0 && !c.isNull(addressIdx)) c.getString(addressIdx) else null
                val date = c.getLong(dateIdx)
                val subId = if (subIdx >= 0 && !c.isNull(subIdx)) c.getInt(subIdx) else null
                rows.add(InboxRow(id, address, body, date, subId))
            }
        }

        if (highestSeen > lastId) {
            prefs.edit().putLong(KEY_LAST_ROW_ID, highestSeen).commit()
        }

        val nowMs = System.currentTimeMillis()
        var enqueuedAny = false
        val repository = SmsRelayRuntime.repository(appContext)
        for (row in rows) {
            try {
                if (row.body.isBlank()) continue
                if (row.date < nowMs - MAX_AGE_MS || row.date > nowMs + FUTURE_TOLERANCE_MS) continue
                if (!platformConfigured) continue
                val sender = row.address?.trim().takeUnless { it.isNullOrEmpty() } ?: "未知号码"
                if (SmsCrossChannelDeduplicator.checkAndMark(appContext, sender, row.body, nowMs)) {
                    RcsFallbackSettings.recordDedupSkipped(appContext)
                    continue
                }
                val snapshot = runCatching {
                    SmsRelayRuntime.captureSubscription(appContext, null, row.subId)
                }.getOrNull()
                val payload = SmsRelayPayload.fromSms(
                    sender = sender,
                    body = row.body,
                    messageDateMillis = row.date,
                    receivedAtMillis = nowMs,
                    simSlot = snapshot?.slotIndex,
                    subscriptionSnapshot = snapshot,
                    collectorInstanceId = CollectorIdentityStore(appContext).getOrCreate(),
                    collectorMode = "android_app",
                )
                repository.enqueue(payload)
                if (RelaySwitch.isEnabled(appContext)) {
                    ImmediateUploadPayloadStore.offer(
                        payload,
                        SystemClock.elapsedRealtimeNanos(),
                        null,
                    )
                }
                RcsFallbackSettings.recordForwarded(appContext, "db")
                enqueuedAny = true
            } catch (_: Exception) {
                // Individual row failures never block cursor progress.
            }
        }
        if (enqueuedAny && RelaySwitch.isEnabled(appContext)) {
            SmsRelayUploadRunner.trigger(appContext)
        }
    }

    private data class InboxRow(
        val id: Long,
        val address: String?,
        val body: String,
        val date: Long,
        val subId: Int?,
    )
}
