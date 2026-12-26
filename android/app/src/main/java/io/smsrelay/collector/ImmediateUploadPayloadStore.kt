package io.smsrelay.collector

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Future

data class ImmediateUploadItem(
    val payload: SmsRelayPayload,
    val broadcastReceivedElapsedNanos: Long,
    val persistFuture: Future<Boolean>? = null,
)

/** Holds newly captured payloads until the already-running service drains them. */
object ImmediateUploadPayloadStore {
    private val payloads = ConcurrentLinkedQueue<ImmediateUploadItem>()

    fun offer(
        payload: SmsRelayPayload,
        broadcastReceivedElapsedNanos: Long,
        persistFuture: Future<Boolean>? = null,
    ) {
        payloads.offer(ImmediateUploadItem(payload, broadcastReceivedElapsedNanos, persistFuture))
    }

    fun requeue(item: ImmediateUploadItem) {
        payloads.offer(item)
    }

    fun poll(): ImmediateUploadItem? = payloads.poll()

    fun isEmpty(): Boolean = payloads.isEmpty()

    fun take(clientMessageId: String): ImmediateUploadItem? {
        val iterator = payloads.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.payload.clientMessageId == clientMessageId && payloads.remove(item)) return item
        }
        return null
    }

    fun clear() {
        payloads.clear()
    }

}
