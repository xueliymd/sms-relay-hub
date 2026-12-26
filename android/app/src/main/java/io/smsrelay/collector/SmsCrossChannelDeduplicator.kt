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
    private val lock = Any()

    @Volatile
    private var cached: MutableList<RcsMessageCore.DedupEntry>? = null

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
