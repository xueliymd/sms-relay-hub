package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UploadBatchPlannerTest {
    private fun payload(id: String) = SmsRelayPayload(
        schemaVersion = 1,
        clientMessageId = id,
        receivedAt = "2026-12-24T00:00:00Z",
        sender = "1069",
        body = "code 123456",
    )

    private fun entity(id: String, rowId: Long) = SmsRelayQueueEntity(
        rowId = rowId,
        clientMessageId = id,
        receivedAt = "2026-12-24T00:00:00Z",
        senderCiphertext = "cipher",
        bodyCiphertext = "cipher",
        simSlot = 0,
    )

    @Test
    fun memoryItemAndDbRowWithSameIdAreUploadedOnlyOnce() {
        val batch = UploadBatchPlanner.plan(
            memoryItems = listOf(ImmediateUploadItem(payload("m1"), 500L)),
            pendingEntities = listOf(entity("m1", 10L), entity("m2", 11L)),
            toPayload = { payload(it.clientMessageId) },
        )

        assertEquals(listOf("m1", "m2"), batch.map { it.payload.clientMessageId })
        assertEquals(500L, batch[0].broadcastElapsedNanos)
        assertEquals(null, batch[1].broadcastElapsedNanos)
    }

    @Test
    fun duplicateMemoryEntriesKeepEarliestBroadcastTimestamp() {
        val batch = UploadBatchPlanner.plan(
            memoryItems = listOf(
                ImmediateUploadItem(payload("m1"), 900L),
                ImmediateUploadItem(payload("m1"), 200L),
            ),
            pendingEntities = emptyList(),
            toPayload = { payload(it.clientMessageId) },
        )

        assertEquals(1, batch.size)
        assertEquals(200L, batch.single().broadcastElapsedNanos)
    }

    @Test
    fun invalidDbPayloadIsReportedAndSkippedWithoutBlockingOthers() {
        val invalid = mutableListOf<String>()
        val batch = UploadBatchPlanner.plan(
            memoryItems = emptyList(),
            pendingEntities = listOf(entity("bad", 1L), entity("ok", 2L)),
            toPayload = { entity -> if (entity.clientMessageId == "bad") null else payload(entity.clientMessageId) },
            onInvalidEntity = { invalid.add(it.clientMessageId) },
        )

        assertEquals(listOf("bad"), invalid)
        assertEquals(listOf("ok"), batch.map { it.payload.clientMessageId })
    }

    @Test
    fun limitCapsBatchSizeAndNeverDuplicatesIds() {
        val memory = (0 until 10).map { ImmediateUploadItem(payload("id-$it"), it.toLong()) }
        val batch = UploadBatchPlanner.plan(memory, emptyList(), { payload(it.clientMessageId) }, limit = 4)
        assertEquals(4, batch.size)
        assertEquals(4, batch.map { it.payload.clientMessageId }.toSet().size)
        assertTrue(batch.first().broadcastElapsedNanos != null)
    }
}
