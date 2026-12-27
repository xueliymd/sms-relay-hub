package io.smsrelay.collector

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

/**
 * Best-effort SMS inbox lookup to enrich a broadcast that lacked slot/sub_id extras.
 * Runs on a background executor only when READ_SMS is already granted; never blocks
 * broadcasts that already carry subscription info.
 */
object SmsInboxSubscriptionLookup {

    data class EnrichedSubscription(
        val subscriptionId: Int?,
        val slotIndex: Int?,
    )

    private val projectionCache = ConcurrentHashMap<String, List<String>>()

    /** Detects which optional columns actually exist on this ROM's SMS provider (avoids SQLiteException). */
    fun safeProjection(context: Context, uri: Uri, wanted: List<String>): List<String> {
        val cacheKey = uri.toString() + "|" + wanted.joinToString(",")
        projectionCache[cacheKey]?.let { return it }
        val probe = listOf("_id", "date", "body")
        // First get available column names from a LIMIT 1 query (cheap, indexed).
        val available = runCatching {
            context.applicationContext.contentResolver.query(
                uri,
                null,
                "_id = -1",
                null,
                null,
            )?.use { c -> c.columnNames?.toSet().orEmpty() } ?: emptySet()
        }.getOrDefault(emptySet())
        val result = if (available.isNotEmpty()) {
            wanted.filter { it in available }.let { picked ->
                if (picked.contains("_id") && picked.contains("body") && picked.contains("date")) {
                    picked
                } else {
                    (picked + probe.filter { it in available }).distinct()
                }
            }
        } else {
            wanted
        }.ifEmpty { listOf("_id", "body", "date") }
        projectionCache[cacheKey] = result
        return result
    }

    fun activeSims(context: Context): List<SimSlotResolver.ActiveSim> = runCatching {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) return emptyList()
        val sm = context.applicationContext.getSystemService(SubscriptionManager::class.java)
            ?: return emptyList()
        sm.activeSubscriptionInfoList.orEmpty().mapNotNull { info ->
            val slot = info.simSlotIndex
            if (slot < 0) null else SimSlotResolver.ActiveSim(slot, info.subscriptionId)
        }
    }.getOrDefault(emptyList())

    fun enrich(
        context: Context,
        body: String,
        receivedAtMs: Long,
        hintSubId: Int?,
        hintSlot: Int?,
    ): EnrichedSubscription {
        if (hintSubId != null || hintSlot != null) {
            return EnrichedSubscription(hintSubId, hintSlot)
        }
        val appContext = context.applicationContext
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return EnrichedSubscription(null, null)
        }
        val sims = activeSims(appContext)
        val isMiui = SmsDeliveryRestriction.isMiuiRom(appContext)
        val projection = safeProjection(
            appContext,
            Telephony.Sms.Inbox.CONTENT_URI,
            listOf("date", "address", "body", "sub_id", "sim_id", "phone_id"),
        )
        val matchedSubId = runCatching {
            val rows = ArrayList<SmsIntakeMode.InboxSubCandidate>()
            appContext.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection.toTypedArray(),
                "date >= ? AND date <= ?",
                arrayOf(
                    (receivedAtMs - 120_000L).toString(),
                    (receivedAtMs + 30_000L).toString(),
                ),
                "date DESC",
            )?.use { cursor ->
                val dateIdx = cursor.getColumnIndex("date")
                val bodyIdx = cursor.getColumnIndex("body")
                val subIdx = cursor.getColumnIndex("sub_id")
                val simIdx = cursor.getColumnIndex("sim_id")
                val phoneIdx = cursor.getColumnIndex("phone_id")
                if (dateIdx < 0 || bodyIdx < 0 || (subIdx < 0 && simIdx < 0)) return@use
                var scanned = 0
                while (cursor.moveToNext() && scanned < 40) {
                    scanned++
                    val subCol = if (subIdx >= 0 && !cursor.isNull(subIdx)) cursor.getInt(subIdx) else null
                    val simCol = if (simIdx >= 0 && !cursor.isNull(simIdx)) cursor.getInt(simIdx) else null
                    val slotCol = if (phoneIdx >= 0 && !cursor.isNull(phoneIdx)) cursor.getInt(phoneIdx) else null
                    val resolved = SimSlotResolver.fromInbox(
                        subIdColumn = subCol ?: simCol,
                        slotColumn = slotCol,
                        activeSims = sims,
                        isMiui = isMiui,
                    )
                    rows.add(
                        SmsIntakeMode.InboxSubCandidate(
                            dateMs = cursor.getLong(dateIdx),
                            address = null,
                            body = if (cursor.isNull(bodyIdx)) null else cursor.getString(bodyIdx),
                            subId = resolved.subscriptionId ?: subCol ?: simCol,
                        ),
                    )
                }
            }
            SmsIntakeMode.pickMatchingSubscriptionId(rows, body, receivedAtMs)
        }.getOrNull() ?: return EnrichedSubscription(null, null)

        val slot = runCatching {
            val sm = appContext.getSystemService(SubscriptionManager::class.java) ?: return@runCatching null
            val active = sm.activeSubscriptionInfoList
            active?.firstOrNull { it.subscriptionId == matchedSubId }?.simSlotIndex
                ?.takeIf { it >= 0 }
                ?: if (android.os.Build.VERSION.SDK_INT >= 29) {
                    SubscriptionManager.getSlotIndex(matchedSubId).takeIf { it >= 0 && it < 100 }
                } else null
        }.getOrNull()
        return EnrichedSubscription(matchedSubId, slot)
    }
}
