package com.example.data.local

/**
 * Pure planning for "Fork from here": given a source conversation and its
 * messages, builds the forked conversation plus the copied messages up to
 * and including the chosen message. No Room/Android types, so the rules
 * are unit-testable; OmniRepository persists the plan (and remaps the
 * runway tree nodes/meta to match).
 */
object ConversationFork {

    data class ForkPlan(
        val conversation: ConversationEntity,
        val messages: List<MessageEntity>,
        /** Old message id -> new message id, for tree/meta remapping. */
        val messageIdMap: Map<String, String>
    )

    /**
     * Returns null when [messageId] is not one of [messages] (the caller
     * surfaces that as an error rather than forking the wrong thing).
     * Messages are taken in createdAt order (stable for equal timestamps)
     * and copied inclusively. Copies get fresh ids via [newMessageId],
     * are never left streaming, and comparison groups are remapped so a
     * forked compare row can never merge with the original's.
     */
    fun planFork(
        source: ConversationEntity,
        messages: List<MessageEntity>,
        messageId: String,
        newConversationId: String,
        now: Long,
        newMessageId: (String) -> String,
        newGroupId: (String) -> String = { old -> "fork_$old" }
    ): ForkPlan? {
        val ordered = messages.withIndex()
            .sortedWith(compareBy({ it.value.createdAt }, { it.index }))
            .map { it.value }
        val targetIndex = ordered.indexOfFirst { it.id == messageId }
        if (targetIndex < 0) return null
        val included = ordered.take(targetIndex + 1)

        val idMap = included.associate { it.id to newMessageId(it.id) }
        val groupMap = mutableMapOf<String, String>()
        val copied = included.map { message ->
            message.copy(
                id = idMap.getValue(message.id),
                conversationId = newConversationId,
                comparisonGroupId = message.comparisonGroupId?.let { group ->
                    groupMap.getOrPut(group) { newGroupId(group) }
                },
                isStreaming = false
            )
        }

        val baseTitle = source.title.ifBlank { "Untitled conversation" }
        val fork = source.copy(
            id = newConversationId,
            title = if (baseTitle.endsWith(" (fork)")) baseTitle else "$baseTitle (fork)",
            isPinned = false,
            isArchived = false,
            parentConversationId = source.id,
            forkedFromMessageId = messageId,
            createdAt = now,
            updatedAt = now
        )
        return ForkPlan(conversation = fork, messages = copied, messageIdMap = idMap)
    }

    /**
     * Ancestry chain for [conversation], oldest ancestor first, following
     * parentConversationId through [all]. Stops at a missing parent (the
     * parent may have been deleted) and guards against cycles.
     */
    fun ancestry(
        conversation: ConversationEntity,
        all: List<ConversationEntity>
    ): List<ConversationEntity> {
        val byId = all.associateBy { it.id }
        val chain = mutableListOf<ConversationEntity>()
        val seen = mutableSetOf(conversation.id)
        var parentId = conversation.parentConversationId
        while (parentId != null && parentId !in seen) {
            val parent = byId[parentId] ?: break
            chain.add(parent)
            seen.add(parent.id)
            parentId = parent.parentConversationId
        }
        return chain.asReversed()
    }
}
