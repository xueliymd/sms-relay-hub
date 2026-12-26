package io.smsrelay.manager.state

import io.smsrelay.manager.model.AdminMessage
import io.smsrelay.manager.time.MessageTime
import java.time.Instant

data class SearchMergeResult(
    val items: List<AdminMessage>,
    val hasMore: Boolean,
)

object MessageKeywordFilter {
    fun matches(
        message: AdminMessage,
        keyword: String?,
        deviceId: String? = null,
        simSlot: Int? = null,
    ): Boolean {
        if (deviceId != null && message.deviceId != deviceId) return false
        if (simSlot != null && message.simSlot != simSlot) return false
        val term = keyword?.trim().orEmpty()
        if (term.isEmpty()) return true
        return message.body?.contains(term, ignoreCase = true) == true
    }

    fun mergeIncoming(
        current: List<AdminMessage>,
        incoming: List<AdminMessage>,
        keyword: String?,
        deviceId: String? = null,
        simSlot: Int? = null,
    ): List<AdminMessage> {
        val matched = incoming.filter { matches(it, keyword, deviceId, simSlot) }
        if (matched.isEmpty()) return current

        val indexById = current.mapIndexed { index, message -> message.id to index }.toMap()
        val updated = current.toMutableList()
        val additions = LinkedHashMap<String, AdminMessage>()
        matched.forEach { message ->
            val existingIndex = indexById[message.id]
            if (existingIndex != null) updated[existingIndex] = message else additions[message.id] = message
        }

        val newMessages = additions.values.sortedWith(newestFirstComparator())
        return if (newMessages.isEmpty() && updated == current) current else newMessages + updated
    }

    fun mergeSearchPage(
        existing: List<AdminMessage>,
        page: List<AdminMessage>,
        pageSize: Int,
    ): SearchMergeResult {
        require(pageSize > 0) { "pageSize must be positive" }
        val mergedById = LinkedHashMap<String, AdminMessage>(existing.size + page.size)
        existing.forEach { message ->
            if (!mergedById.containsKey(message.id)) mergedById[message.id] = message
        }
        page.forEach { message ->
            if (!mergedById.containsKey(message.id)) mergedById[message.id] = message
        }
        return SearchMergeResult(
            items = mergedById.values.sortedWith(newestFirstComparator()),
            hasMore = page.size >= pageSize,
        )
    }

    private fun newestFirstComparator(): Comparator<AdminMessage> =
        compareByDescending<AdminMessage> { MessageTime.parse(it.createdAt) ?: Instant.MIN }
            .thenByDescending { it.createdAt }
            .thenByDescending { it.id }
}
