package io.smsrelay.collector

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Telephony
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cross-brand database fallback channel (inspired by upstream capcom6/android-sms-gateway
 * SmsContentObserver, extended for MIUI / EMUI / OriginOS / ColorOS quirks).
 *
 * Why this channel is essential:
 *  - CarrierMessagingService / OEM filters (e.g. MIUI 10018, Verizon on Pixel, some EMUI service-SMS
 *    interceptors) can drop SMS_RECEIVED while the message still lands in content://sms.
 *
 * Key fixes over the old implementation:
 *  1. Registers on parent URI `content://sms` (notifyForDescendants=true). AOSP and MIUI SmsProvider
 *     both call `setNotificationUri(cr, content://sms)` and `notifyChange(content://sms)` — Android
 *     only dispatches notifications to observers registered on that URI or an ancestor, never a
 *     child URI like `content://sms/inbox`. The old code therefore never received change callbacks.
 *  2. Always polls once immediately on start (ContentObserver callbacks are edge-triggered only;
 *     SMS written while the process was dead must be caught up).
 *  3. Detects available columns once and uses an explicit projection (never `projection = null`).
 *  4. Tracks exact broadcast-handled fingerprints (date + body SHA-256) for 30 minutes, so a row
 *     already sent by broadcast is NEVER sent a second time by DB fallback, even across process
 *     restarts or after the 90s fuzzy dedup window expires.
 *  5. Surfaces query failures / MIUI 10018 restrictions in SmsRelayStatusStore instead of failing silently.
 */
object SmsInboxObserverController {
    private const val PREFS = "sms_inbox_observer_state"
    private const val KEY_INITIALIZED = "cursor_initialized"
    private const val KEY_LAST_ROW_ID = "last_row_id"
    private const val KEY_HANDLED_FPS = "broadcast_handled_fps_v1"
    private const val KEY_LAST_ERROR = "last_poll_error"
    private const val KEY_LAST_POLL_AT = "last_poll_at"

    /** Debounce after ContentObserver notification: fast but gives multi-part SMS time to merge. */
    private const val DEBOUNCE_MS = 350L
    private const val PERIODIC_MS = 5_000L
    private const val MAX_AGE_MS = 10 * 60_000L
    private const val FUTURE_TOLERANCE_MS = 5 * 60_000L
    private const val HANDLED_FP_RETAIN_MS = 30 * 60_000L
    private const val MAX_HANDLED_FPS = 120
    private const val MAX_ROWS_PER_POLL = 100

    private val PARENT_SMS_URI: Uri = Uri.parse("content://sms")
    private val lock = Any()
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var observer: ContentObserver? = null
    /**
     * Two-tier fingerprint storage so the SMS broadcast main thread NEVER touches SharedPreferences
     * or JSON: [freshHandledFingerprints] is an O(1) lock-free map written on broadcast; [handledFingerprints]
     * is the merged persisted map only ever touched on background threads under [lock].
     */
    private val freshHandledFingerprints = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val handledFingerprints = HashMap<String, Long>()
    private var handledLoaded: Boolean = false
    private val persistScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val fingerprintPersistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "sms-fp-persist").apply { isDaemon = true }
    }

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

    /** Preload fingerprint map on background thread so SMS broadcast onReceive() never parses JSON on main thread. */
    fun preWarm(context: Context) {
        val appContext = context.applicationContext
        Thread({
            synchronized(lock) {
                prefs(appContext)
                loadHandledFingerprintsLocked(appContext)
                mergeFreshIntoLocked(System.currentTimeMillis())
            }
        }, "sms-fp-prewarm").start()
    }

    fun lastPollError(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_ERROR, null)?.takeIf { it.isNotBlank() }

    fun lastPollAt(context: Context): Long =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_POLL_AT, 0L)

    fun ensureStarted(context: Context) {
        val appContext = context.applicationContext
        if (SmsIntakeMode.isNotificationMode(appContext) ||
            !RcsFallbackSettings.isDbObserverEnabled(appContext) ||
            !hasReadSms(appContext)
        ) {
            stop(appContext)
            return
        }
        val h: Handler
        val thread: HandlerThread
        synchronized(lock) {
            if (registered) {
                handler?.removeCallbacks(pollRunnable)
                handler?.postDelayed(pollRunnable, DEBOUNCE_MS)
                return
            }
            thread = handlerThread ?: HandlerThread("sms-inbox-observer").apply {
                isDaemon = true
                start()
            }.also { handlerThread = it }
            h = handler ?: Handler(thread.looper).also { handler = it }
            // Mark registering synchronously (on lock) so concurrent ensureStarted calls don't double-register,
            // then run ALL DB/cursor work on observer HandlerThread (never block main thread with a latch).
            registered = true
        }
        h.post {
            synchronized(lock) {
                if (!registered || appContextHolder != null) return@synchronized
                loadHandledFingerprintsLocked(appContext)
                mergeFreshIntoLocked(System.currentTimeMillis())
                val initialized = initCursorIfNeeded(appContext, h)
                if (!initialized) {
                    registered = false
                    return@synchronized
                }
                val obs = object : ContentObserver(h) {
                    override fun onChange(selfChange: Boolean, uri: Uri?) {
                        h.removeCallbacks(pollRunnable)
                        h.postDelayed(pollRunnable, DEBOUNCE_MS)
                    }
                }
                val ok = runCatching {
                    appContext.contentResolver.registerContentObserver(PARENT_SMS_URI, true, obs)
                    true
                }.getOrDefault(false)
                if (!ok) {
                    registered = false
                    prefs(appContext).edit()
                        .putString(KEY_LAST_ERROR, "注册短信数据库监听被系统拒绝").apply()
                    return@synchronized
                }
                appContextHolder = appContext
                observer = obs
                // Immediate catch-up on start (edge-triggered ContentObserver misses process-offline SMS).
                h.removeCallbacks(pollRunnable)
                h.post(pollRunnable)
                h.removeCallbacks(periodicRunnable)
                h.postDelayed(periodicRunnable, PERIODIC_MS)
            }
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

    /** Called on intake-mode switch: moves cursor to current MAX(_id) so the other channel's SMS aren't replayed. */
    fun resetCursorToNow(context: Context) {
        val appContext = context.applicationContext
        Thread {
            val maxId = queryMaxRowId(appContext)
            prefs(appContext).edit()
                .putBoolean(KEY_INITIALIZED, true)
                .putLong(KEY_LAST_ROW_ID, maxId)
                .apply()
            refresh(appContext)
        }.start()
    }

    /**
     * Called from broadcast path (cheap: pure in-memory + SharedPreferences write, NO SQL query).
     * Prevents DB fallback from uploading the same SMS again when the ContentObserver later sees the row.
     */
    fun markBroadcastHandled(
        context: Context,
        sender: String,
        body: String,
        messageDateMillis: Long,
        handledAtMillis: Long,
        precomputedBodyHash: String? = null,
    ) {
        if (body.isBlank()) return
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val hash = precomputedBodyHash ?: SmsCrossChannelDeduplicator.sha256Hex(body)
        // O(1) lock-free put under BOTH timestamps (carrier PDU time + phone receipt time) to absorb skew.
        freshHandledFingerprints["${messageDateMillis / 10_000L}:$hash"] = nowMs
        if (Math.abs(handledAtMillis - messageDateMillis) > 10_000L) {
            freshHandledFingerprints["${handledAtMillis / 10_000L}:$hash"] = nowMs
        }
        if (freshHandledFingerprints.size > MAX_HANDLED_FPS * 2) {
            val cutoff = nowMs - HANDLED_FP_RETAIN_MS
            val iter = freshHandledFingerprints.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value < cutoff) iter.remove()
            }
        }
        scheduleFingerprintPersist(appContext)
    }

    private fun scheduleFingerprintPersist(appContext: Context) {
        if (!persistScheduled.compareAndSet(false, true)) return
        fingerprintPersistExecutor.execute {
            try {
                // Coalesce bursts of broadcasts into a single batched write.
                Thread.sleep(300L)
                val json = synchronized(lock) {
                    val now = System.currentTimeMillis()
                    loadHandledFingerprintsLocked(appContext)
                    mergeFreshIntoLocked(now)
                    val arr = JSONArray()
                    for ((k, t) in handledFingerprints) {
                        arr.put(JSONObject().put("k", k).put("t", t))
                    }
                    arr.toString()
                }
                runCatching {
                    prefs(appContext).edit().putString(KEY_HANDLED_FPS, json).apply()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                persistScheduled.set(false)
            }
        }
    }

    private fun mergeFreshIntoLocked(nowMs: Long) {
        val it = freshHandledFingerprints.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value <= HANDLED_FP_RETAIN_MS) {
                val prev = handledFingerprints[e.key]
                if (prev == null || e.value > prev) handledFingerprints[e.key] = e.value
            }
            it.remove()
        }
        pruneHandledLocked(nowMs)
    }

    /** Runs on observer HandlerThread only. Checks fresh broadcast map first, then persisted map. */
    private fun isBroadcastHandledNow(context: Context, rowDateMs: Long, body: String): Boolean {
        val digest = SmsCrossChannelDeduplicator.sha256Hex(body)
        val baseBucket = rowDateMs / 10_000L
        // Check ±20s window of buckets for THIS exact body hash (never fuzzy/token-based, so distinct
        // messages with different timestamps are not swallowed; only exact same text from same broadcast).
        for (b in (baseBucket - 2)..(baseBucket + 2)) {
            if (freshHandledFingerprints.containsKey("$b:$digest")) return true
        }
        // Merge fresh keys on background observer thread and check persisted map:
        synchronized(lock) {
            val now = System.currentTimeMillis()
            loadHandledFingerprintsLocked(context)
            mergeFreshIntoLocked(now)
            for (b in (baseBucket - 2)..(baseBucket + 2)) {
                if (handledFingerprints.containsKey("$b:$digest")) return true
            }
        }
        return false
    }

    private fun pruneHandledLocked(nowMs: Long) {
        val it = handledFingerprints.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value > HANDLED_FP_RETAIN_MS) it.remove()
        }
        while (handledFingerprints.size > MAX_HANDLED_FPS) {
            val firstKey = handledFingerprints.keys.firstOrNull() ?: break
            handledFingerprints.remove(firstKey)
        }
    }

    /** Must be called on a background thread only (never on main thread). */
    private fun loadHandledFingerprintsLocked(context: Context) {
        if (handledLoaded) return
        handledLoaded = true
        val raw = prefs(context).getString(KEY_HANDLED_FPS, null) ?: return
        val now = System.currentTimeMillis()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val k = obj.optString("k", "")
                val t = obj.optLong("t", 0L)
                if (k.isNotEmpty() && t > 0L && now - t <= HANDLED_FP_RETAIN_MS) {
                    val prev = handledFingerprints[k]
                    if (prev == null || t > prev) handledFingerprints[k] = t
                }
            }
        }
        pruneHandledLocked(now)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun hasReadSms(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun initCursorIfNeeded(context: Context, handler: Handler): Boolean {
        val p = prefs(context)
        if (p.getBoolean(KEY_INITIALIZED, false)) return true
        return runCatching { initializeCursorFromDb(context, p) }.getOrDefault(false)
    }

    private fun initializeCursorFromDb(context: Context, p: android.content.SharedPreferences): Boolean {
        val maxId = queryMaxRowId(context)
        return p.edit()
            .putBoolean(KEY_INITIALIZED, true)
            .putLong(KEY_LAST_ROW_ID, maxId)
            .commit()
    }

    private fun queryMaxRowId(context: Context): Long {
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
            var result = 0L
            var ok = false
            cursor.use { c ->
                if (c.columnCount > 0 && c.moveToFirst()) {
                    result = c.getLong(0)
                    ok = true
                }
            }
            if (ok) return result
        }
        return 0L
    }

    private fun pollNowInternal() {
        val appContext = appContextHolder ?: return
        if (!registered || SmsIntakeMode.isNotificationMode(appContext) ||
            !RcsFallbackSettings.isDbObserverEnabled(appContext) || !hasReadSms(appContext)
        ) {
            return
        }
        val p = prefs(appContext)
        val lastId = p.getLong(KEY_LAST_ROW_ID, 0L)
        var highestSeen = lastId

        val uri = Telephony.Sms.Inbox.CONTENT_URI
        val wantedColumns = listOf("_id", "address", "body", "date", "sub_id", "sim_id", "phone_id")
        val projection = SmsInboxSubscriptionLookup.safeProjection(appContext, uri, wantedColumns)
        val sims = SmsInboxSubscriptionLookup.activeSims(appContext)
        val isMiui = SmsDeliveryRestriction.isMiuiRom(appContext)
        val miuiBlocked = isMiui && !SmsDeliveryRestriction.isMiuiNotificationSmsAllowed(appContext)

        val queryResult = runCatching {
            appContext.contentResolver.query(
                uri,
                projection.toTypedArray(),
                "_id > ?",
                arrayOf(lastId.toString()),
                "_id ASC",
            )
        }
        val cursor = queryResult.getOrElse { err ->
            p.edit()
                .putString(KEY_LAST_ERROR, "读库异常：${err.javaClass.simpleName}")
                .putLong(KEY_LAST_POLL_AT, System.currentTimeMillis())
                .apply()
            return
        }
        if (cursor == null) {
            p.edit()
                .putString(KEY_LAST_ERROR, "系统短信库返回空游标（被系统限制读取）")
                .putLong(KEY_LAST_POLL_AT, System.currentTimeMillis())
                .apply()
            return
        }

        data class InboxRow(
            val id: Long,
            val address: String?,
            val body: String,
            val date: Long,
            val subCol: Int?,
            val slotCol: Int?,
        )

        val rows = ArrayList<InboxRow>()
        var readOk = true
        try {
            cursor.use { c ->
                val idIdx = c.getColumnIndex("_id")
                val addressIdx = c.getColumnIndex("address")
                val bodyIdx = c.getColumnIndex("body")
                val dateIdx = c.getColumnIndex("date")
                val subIdx = c.getColumnIndex("sub_id")
                val simIdx = c.getColumnIndex("sim_id")
                val phoneIdx = c.getColumnIndex("phone_id")
                if (idIdx < 0 || bodyIdx < 0 || dateIdx < 0) {
                    readOk = false
                    return@use
                }
                while (c.moveToNext() && rows.size < MAX_ROWS_PER_POLL) {
                    val id = c.getLong(idIdx)
                    if (id > highestSeen) highestSeen = id
                    val body = if (!c.isNull(bodyIdx)) c.getString(bodyIdx).orEmpty() else ""
                    val address = if (addressIdx >= 0 && !c.isNull(addressIdx)) c.getString(addressIdx) else null
                    val date = c.getLong(dateIdx)
                    val subCol = when {
                        subIdx >= 0 && !c.isNull(subIdx) -> c.getInt(subIdx)
                        simIdx >= 0 && !c.isNull(simIdx) -> c.getInt(simIdx)
                        else -> null
                    }
                    val slotCol = if (phoneIdx >= 0 && !c.isNull(phoneIdx)) c.getInt(phoneIdx) else null
                    rows.add(InboxRow(id, address, body, date, subCol, slotCol))
                }
            }
        } catch (t: Throwable) {
            readOk = false
            p.edit().putString(KEY_LAST_ERROR, "遍历短信游标异常：${t.javaClass.simpleName}").apply()
        }
        if (!readOk) return

        // Advance cursor BEFORE network upload so failures never spin on one row.
        if (highestSeen > lastId) {
            p.edit().putLong(KEY_LAST_ROW_ID, highestSeen).commit()
        }

        val nowMs = System.currentTimeMillis()
        p.edit()
            .putLong(KEY_LAST_POLL_AT, nowMs)
            .putString(
                KEY_LAST_ERROR,
                if (miuiBlocked) {
                    "MIUI「通知类短信」权限未开启，服务号短信在数据库中被系统隐藏"
                } else {
                    ""
                },
            )
            .apply()

        val platformConfigured = SmsRelayRuntime.config(appContext) != null
        if (!platformConfigured) return

        var enqueuedAny = false
        val repository = SmsRelayRuntime.repository(appContext)
        for (row in rows) {
            try {
                if (row.body.isBlank()) continue
                if (row.date < nowMs - MAX_AGE_MS || row.date > nowMs + FUTURE_TOLERANCE_MS) continue
                val alreadyBroadcasted = isBroadcastHandledNow(appContext, row.date, row.body)
                if (alreadyBroadcasted) {
                    RcsFallbackSettings.recordDedupSkipped(appContext)
                    continue
                }
                if (!ForwardingFilterSettings.shouldForward(appContext, row.body)) {
                    continue
                }
                val sender = row.address?.trim().takeUnless { it.isNullOrEmpty() } ?: "未知号码"
                if (SmsCrossChannelDeduplicator.checkAndMark(appContext, sender, row.body, nowMs)) {
                    RcsFallbackSettings.recordDedupSkipped(appContext)
                    continue
                }
                // SIM resolution: validate ambiguous columns against CURRENT active subscriptions.
                val resolved = SimSlotResolver.fromInbox(
                    subIdColumn = row.subCol,
                    slotColumn = row.slotCol,
                    activeSims = sims,
                    isMiui = isMiui,
                )
                val effectiveSlot = resolved.slotIndex ?: resolved.subscriptionId?.let { sid ->
                    if (android.os.Build.VERSION.SDK_INT >= 29) {
                        runCatching { SubscriptionManager.getSlotIndex(sid) }.getOrNull()
                            ?.takeIf { it >= 0 && it < 100 }
                    } else null
                }
                val snapshot = runCatching {
                    val primary = SmsRelayRuntime.captureSubscription(
                        appContext,
                        effectiveSlot,
                        resolved.subscriptionId,
                    )
                    if (primary.slotIndex != null || primary.phoneNumber != null) {
                        primary
                    } else {
                        runCatching {
                            SubscriptionSnapshotProvider(appContext).captureActiveSimFallback(true)
                        }.getOrNull() ?: primary
                    }
                }.getOrNull()

                val payload = SmsRelayPayload.fromSms(
                    sender = sender,
                    body = row.body,
                    messageDateMillis = row.date,
                    receivedAtMillis = nowMs,
                    simSlot = snapshot?.slotIndex ?: effectiveSlot,
                    subscriptionSnapshot = snapshot,
                    collectorInstanceId = CollectorIdentityStore(appContext).getOrCreate(),
                    collectorVersion = BuildConfig.VERSION_NAME,
                    collectorMode = "android_app",
                )
                repository.enqueue(payload)
                if (RelaySwitch.isEnabled(appContext)) {
                    ImmediateUploadPayloadStore.offer(payload, SystemClock.elapsedRealtimeNanos(), null)
                    SmsRelayStatusStore(appContext).record("数据库补漏通道已捕获并加入上报队列")
                } else {
                    SmsRelayStatusStore(appContext).record("已加入本地队列（转发已暂停，恢复后自动补传）")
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
}
