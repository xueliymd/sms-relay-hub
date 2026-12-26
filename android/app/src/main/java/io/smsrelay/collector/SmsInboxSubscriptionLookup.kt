package io.smsrelay.collector

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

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
        val matchedSubId = runCatching {
            val rows = ArrayList<SmsIntakeMode.InboxSubCandidate>()
            appContext.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf("date", "address", "body", "sub_id"),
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
                if (dateIdx < 0 || bodyIdx < 0 || subIdx < 0) return@use
                var scanned = 0
                while (cursor.moveToNext() && scanned < 40) {
                    scanned++
                    val subId = if (cursor.isNull(subIdx)) null else cursor.getInt(subIdx)
                    rows.add(
                        SmsIntakeMode.InboxSubCandidate(
                            dateMs = cursor.getLong(dateIdx),
                            address = null,
                            body = if (cursor.isNull(bodyIdx)) null else cursor.getString(bodyIdx),
                            subId = subId,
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
        }.getOrNull()
        return EnrichedSubscription(matchedSubId, slot)
    }
}
