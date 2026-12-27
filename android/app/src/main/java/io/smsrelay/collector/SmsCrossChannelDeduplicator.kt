package io.smsrelay.collector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cross-channel deduplicator (SMS broadcast vs RCS notification vs SMS ContentObserver).
 *
 * Persists only SHA-256 hashes and timestamps (never message bodies or senders) in private
 * SharedPreferences so duplicates are still suppressed if the process restarts between
 * a notification callback and a delayed SMS broadcast.
 */
object SmsCrossChannelDeduplicator {
    private const val PREFS = "sms_cross_channel_dedup"
    private const val KEY_ENTRIES = "entries_v1"
    private const val KEY_BCAST_EXACT = "bcast_exact_v1"
    private val lock = Any()
    // In-memory exact broadcast keys for sub-millisecond lookup on SMS hot path.
    private val broadcastExactKeys = LinkedHashMap<String, Long>()
    @Volatile
    private var broadcastKeysLoaded: Boolean = false

    @Volatile
    private var cached: MutableList<RcsMessageCore.DedupEntry>? = null

    /**
     * Broadcast-only exact deduplication.
     * Returns true ONLY when the EXACT same SMS broadcast was already delivered to our process
     * (e.g. manifest receiver + runtime receiver both fired for the same broadcast).
     * NEVER uses fuzzy prefix or OTP-digit rules — a second distinct SMS with the same verification
     * code must NEVER be swallowed on the broadcast primary path.
     */
    fun checkAndMarkBroadcastExact(
        context: Context,
        body: String,
        messageDateMs: Long,
        capturedAtMs: Long = System.currentTimeMillis(),
        precomputedBodyHash: String? = null,
        senderKey: String = "",
        simKey: String = "",
    ): Boolean = synchronized(lock) {
        val appContext = context.applicationContext
        // NEVER load SharedPreferences from disk on broadcast main thread!
        // Lazy-init empty map if preWarm hasn't run; background persist merges safely.
        if (!broadcastKeysLoaded) {
            broadcastKeysLoaded = true
            persistExecutor.execute {
                loadBroadcastKeysFromDiskOnly(appContext)
            }
        }
        val now = capturedAtMs
        val it = broadcastExactKeys.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value !in 0..BROADCAST_EXACT_RETAIN_MS) it.remove()
        }
        val bodyHash = precomputedBodyHash ?: sha256Hex(body)
        // Fingerprint = sender + explicit SIM hint + body hash (same for manifest & runtime delivery of same PDU).
        val senderHash = sha256Hex(senderKey.trim())
        val fpPrefix = "$senderHash:$simKey:$bodyHash"
        for ((k, ts) in broadcastExactKeys) {
            val sep = k.lastIndexOf('|')
            if (sep <= 0) continue
            val kFp = k.substring(0, sep)
            val kDate = k.substring(sep + 1).toLongOrNull() ?: 0L
            if (kFp != fpPrefix) continue
            // Same PDU (identical carrier timestamp within 2s, or missing carrier date within 12s) => duplicate delivery.
            if (kDate > 0L && messageDateMs > 0L && kotlin.math.abs(kDate - messageDateMs) <= 2_000L) {
                return@synchronized true
            }
            if ((kDate == 0L || messageDateMs == 0L) && now - ts in 0..12_000L) {
                return@synchronized true
            }
        }
        broadcastExactKeys["$fpPrefix|$messageDateMs"] = now
        if (broadcastExactKeys.size > 64) {
            val cutoff = now - BROADCAST_EXACT_RETAIN_MS
            val iter2 = broadcastExactKeys.entries.iterator()
            while (iter2.hasNext()) {
                if (iter2.next().value < cutoff) iter2.remove()
            }
        }
        scheduleExactPersist(appContext)
        false
    }

    private val exactPersistPending = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun scheduleExactPersist(appContext: Context) {
        if (!exactPersistPending.compareAndSet(false, true)) return
        persistExecutor.execute {
            try {
                Thread.sleep(250L)
                val snapshot: Map<String, Long>
                synchronized(lock) { snapshot = broadcastExactKeys.toMap() }
                val arr = org.json.JSONArray()
                for ((k, t) in snapshot) {
                    val sep = k.lastIndexOf('|')
                    if (sep <= 0) continue
                    arr.put(
                        org.json.JSONObject()
                            .put("f", k.substring(0, sep))
                            .put("d", k.substring(sep + 1).toLongOrNull() ?: 0L)
                            .put("t", t),
                    )
                }
                appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_BCAST_EXACT, arr.toString()).apply()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                exactPersistPending.set(false)
            }
        }
    }

    fun preWarm(context: Context) {
        val appContext = context.applicationContext
        persistExecutor.execute { loadBroadcastKeysFromDiskOnly(appContext) }
    }

    private fun loadBroadcastKeysFromDiskOnly(appContext: Context) {
        val raw = runCatching {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_BCAST_EXACT, null)
        }.getOrNull() ?: return
        synchronized(lock) {
            runCatching {
                val arr = org.json.JSONArray(raw)
                val now = System.currentTimeMillis()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val d = o.optLong("d", 0L)
                    val fp = o.optString("f", "")
                    val t = o.optLong("t", 0L)
                    if (fp.isNotEmpty() && t > 0L && now - t <= BROADCAST_EXACT_RETAIN_MS) {
                        val k = "$fp|$d"
                        val prev = broadcastExactKeys[k]
                        if (prev == null || t > prev) broadcastExactKeys[k] = t
                    }
                }
            }
        }
    }

    fun sha256Hex(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private const val BROADCAST_EXACT_RETAIN_MS = 120_000L
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "sms-dedup-persist").apply { isDaemon = true }
    }

    /** Returns true when this message was already captured on another channel in the window. */
    fun checkAndMark(
        context: Context,
        sender: String,
        body: String,
        capturedAtMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val entries = cached ?: loadEntries(prefs.getString(KEY_ENTRIES, null)).toMutableList().also {
            cached = it
        }
        val fresh = RcsMessageCore.pruneEntries(entries, capturedAtMs)
        val duplicate = RcsMessageCore.isDuplicate(fresh, sender, body, capturedAtMs)
        if (duplicate) {
            // Keep the earliest capture timestamp for an already-known body, still refresh storage below.
            cached = fresh.toMutableList()
            return@synchronized true
        }
        val entry = RcsMessageCore.buildDedupEntry(sender, body, capturedAtMs)
        val updated = fresh.toMutableList()
        if (entry != null) updated.add(entry)
        cached = updated
        prefs.edit().putString(KEY_ENTRIES, serializeEntries(updated)).apply()
        false
    }

    private fun loadEntries(raw: String?): List<RcsMessageCore.DedupEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val out = ArrayList<RcsMessageCore.DedupEntry>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                out.add(
                    RcsMessageCore.DedupEntry(
                        capturedAtMs = item.optLong("t", 0L),
                        bodyHash = item.optString("b", ""),
                        prefixHash = item.optString("p", ""),
                        bodyLength = item.optInt("l", 0),
                        senderHash = item.optString("s", ""),
                        senderTailHash = item.optString("st", ""),
                        tokenHashes = item.optJSONArray("th")?.let { arr ->
                            buildSet {
                                for (i in 0 until arr.length()) {
                                    val v = arr.optString(i, "")
                                    if (v.isNotEmpty()) add(v)
                                }
                            }
                        }.orEmpty(),
                    ),
                )
            }
            out.filter { it.bodyHash.isNotEmpty() && it.capturedAtMs > 0L }
        }.getOrDefault(emptyList())
    }

    private fun serializeEntries(entries: List<RcsMessageCore.DedupEntry>): String {
        val array = JSONArray()
        for (entry in RcsMessageCore.pruneEntries(entries, System.currentTimeMillis())) {
            val obj = JSONObject()
                .put("t", entry.capturedAtMs)
                .put("b", entry.bodyHash)
                .put("p", entry.prefixHash)
                .put("l", entry.bodyLength)
                .put("s", entry.senderHash)
                .put("st", entry.senderTailHash)
            if (entry.tokenHashes.isNotEmpty()) {
                val tokenArr = JSONArray()
                for (hash in entry.tokenHashes) tokenArr.put(hash)
                obj.put("th", tokenArr)
            }
            array.put(obj)
        }
        return array.toString()
    }
}
