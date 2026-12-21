package com.example

import com.example.data.knowledge.KnowledgeChunkInput
import com.example.data.knowledge.KnowledgeImportKind
import com.example.data.knowledge.KnowledgeRag
import com.example.data.local.ConversationEntity
import com.example.data.local.ConversationFork
import com.example.data.local.MessageEntity
import com.example.data.memory.AerodockMemory
import com.example.data.memory.MemoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric runner so org.json (memory storage) behaves like on a device.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Part1KnowledgeMemoryForkTest {

    // ---------- Knowledge: chunking ----------

    @Test
    fun chunking_blankTextYieldsNoChunks() {
        assertTrue(KnowledgeRag.chunkText("").isEmpty())
        assertTrue(KnowledgeRag.chunkText("  \n\n  ").isEmpty())
    }

    @Test
    fun chunking_keepsParagraphsAndRespectsLimit() {
        val text = (1..12).joinToString("\n\n") { "Paragraph $it " + "word ".repeat(30) }
        val chunks = KnowledgeRag.chunkText(text, maxChars = 400, overlapChars = 50)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.isNotBlank() && it.length <= 400 })
        assertTrue(chunks.first().contains("Paragraph 1"))
        assertTrue(chunks.last().contains("Paragraph 12"))
    }

    @Test
    fun chunking_hardSplitsLongUnbrokenTextWithOverlap() {
        val text = "x".repeat(1_000)
        val chunks = KnowledgeRag.chunkText(text, maxChars = 300, overlapChars = 60)
        assertTrue(chunks.size >= 4)
        assertTrue(chunks.all { it.length <= 300 })
    }

    @Test
    fun chunking_splitsLongParagraphOnSentences() {
        val text = (1..40).joinToString(" ") { "Sentence number $it explains topic $it clearly." }
        val chunks = KnowledgeRag.chunkText(text, maxChars = 250, overlapChars = 40)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 250 })
        assertTrue(chunks.joinToString(" ").contains("Sentence number 40"))
    }

    // ---------- Knowledge: tokenising / BM25 ----------

    private fun chunk(
        id: String,
        doc: String,
        title: String,
        index: Int,
        text: String,
        active: Boolean = true
    ) = KnowledgeChunkInput(id, doc, title, index, text, active)

    @Test
    fun tokenize_removesStopwordsAndShortTokens() {
        assertEquals(
            listOf("laser", "alarm", "exhibition"),
            KnowledgeRag.tokenize("What is the laser alarm for my exhibition?")
        )
        assertTrue(KnowledgeRag.tokenize("what is the").isEmpty())
    }

    @Test
    fun bm25_ranksRelevantChunkFirstWithScoreAndMatchedTerms() {
        val chunks = listOf(
            chunk("c1", "d1", "Cooking", 0, "Boil rice with water and a pinch of salt."),
            chunk(
                "c2", "d2", "LaserGuard", 0,
                "The laser alarm triggers a buzzer when the beam is broken. " +
                    "The laser sensor sits opposite the emitter."
            ),
            chunk("c3", "d3", "Football", 0, "Sprint training improves acceleration.")
        )
        val results = KnowledgeRag.search("laser alarm buzzer", chunks, topK = 4)
        assertTrue(results.isNotEmpty())
        assertEquals("c2", results.first().chunkId)
        assertTrue(results.first().score > 0.0)
        assertEquals(listOf("laser", "alarm", "buzzer"), results.first().matchedTerms)
        assertTrue(results.first().snippet.contains("laser", ignoreCase = true))
        // Unrelated chunks score zero and are excluded.
        assertFalse(results.any { it.chunkId == "c3" })
    }

    @Test
    fun bm25_pausedDocumentIsSkippedEntirely() {
        val chunks = listOf(
            chunk("c1", "d1", "Paused notes", 0, "laser alarm laser alarm laser", active = false),
            chunk("c2", "d2", "Active notes", 0, "A laser alarm for the exhibition.")
        )
        val results = KnowledgeRag.search("laser alarm", chunks, topK = 4)
        assertEquals(listOf("c2"), results.map { it.chunkId })

        val onlyPaused = KnowledgeRag.search("laser alarm", listOf(chunks.first()), topK = 4)
        assertTrue(onlyPaused.isEmpty())
    }

    @Test
    fun bm25_stopwordOnlyQueryAndTopK() {
        val chunks = (1..6).map {
            chunk("c$it", "d$it", "Doc $it", 0, "kotlin compose room database note $it")
        }
        assertTrue(KnowledgeRag.search("what is the", chunks).isEmpty())
        assertEquals(2, KnowledgeRag.search("kotlin room", chunks, topK = 2).size)
        assertTrue(KnowledgeRag.search("kotlin", chunks, topK = 0).isEmpty())
    }

    @Test
    fun promptBlock_includesOnlyChunksThatFitBudget() {
        val chunks = listOf(
            chunk("c1", "d1", "Alpha", 0, "laser " + "beam ".repeat(60)),
            chunk("c2", "d2", "Beta", 0, "laser " + "sensor ".repeat(60))
        )
        val results = KnowledgeRag.search("laser", chunks, topK = 4)
        assertEquals(2, results.size)

        val (block, included) = KnowledgeRag.buildPromptBlock(results, maxChars = 500)
        assertNotNull(block)
        assertEquals(1, included.size)
        assertTrue(block!!.contains("[Source: ${included.first().documentTitle}"))
        assertTrue(block.length <= 500)

        val (none, noneIncluded) = KnowledgeRag.buildPromptBlock(results, maxChars = 10)
        assertNull(none)
        assertTrue(noneIncluded.isEmpty())
    }

    @Test
    fun importClassification_andPdfPlaceholderDetection() {
        assertEquals(KnowledgeImportKind.TEXT, KnowledgeRag.classifyImport("notes.md", null))
        assertEquals(KnowledgeImportKind.TEXT, KnowledgeRag.classifyImport("data.csv", "text/csv"))
        assertEquals(KnowledgeImportKind.TEXT, KnowledgeRag.classifyImport("Main.kt", null))
        assertEquals(KnowledgeImportKind.PDF, KnowledgeRag.classifyImport("book.pdf", null))
        assertEquals(
            KnowledgeImportKind.UNSUPPORTED,
            KnowledgeRag.classifyImport("photo.png", "image/png")
        )
        assertTrue(KnowledgeRag.isPdfPlaceholderText("[PDF Document attached: 3 page(s), 123 bytes]"))
        assertTrue(KnowledgeRag.isPdfPlaceholderText("  "))
        assertFalse(KnowledgeRag.isPdfPlaceholderText("Chapter one: real extracted text."))
    }

    // ---------- Memory: migration / filter / cap ----------

    @Test
    fun memory_legacyPlainStringsMigrateToEntries() {
        val entries = AerodockMemory.parseStored(
            """["Likes football","Project is LaserGuard"]""",
            now = 1_000L
        )
        assertEquals(2, entries.size)
        assertEquals("Likes football", entries[0].text)
        assertEquals(AerodockMemory.DEFAULT_CATEGORY, entries[0].category)
        assertTrue(entries.all { it.enabled })
        assertTrue(entries.all { it.updatedAt == 1_000L })
        assertTrue(entries.all { it.id.startsWith("migrated-") })
        // Deterministic ids: a second parse gives the same ids.
        val again = AerodockMemory.parseStored(
            """["Likes football","Project is LaserGuard"]""",
            now = 2_000L
        )
        assertEquals(entries.map { it.id }, again.map { it.id })
    }

    @Test
    fun memory_objectEntriesRoundTrip() {
        val original = listOf(
            MemoryEntry("id-1", "Prefers Hindi replies", "Preference", true, 111L),
            MemoryEntry("id-2", "Exam in March", "School", false, 222L)
        )
        val parsed = AerodockMemory.parseStored(AerodockMemory.serialize(original))
        assertEquals(original, parsed)
    }

    @Test
    fun memory_unknownCategoryNormalisesToGeneral() {
        val entries = AerodockMemory.parseStored(
            """[{"id":"x","text":"Fact","category":"Nope","enabled":true,"updatedAt":5}]"""
        )
        assertEquals(AerodockMemory.DEFAULT_CATEGORY, entries.single().category)
        assertEquals("School", AerodockMemory.normalizeCategory(" school "))
    }

    @Test
    fun memory_filterByCategory() {
        val entries = listOf(
            MemoryEntry("1", "A", "School", true, 1L),
            MemoryEntry("2", "B", "Project", true, 2L),
            MemoryEntry("3", "C", "School", false, 3L)
        )
        assertEquals(3, AerodockMemory.filterEntries(entries, null).size)
        assertEquals(3, AerodockMemory.filterEntries(entries, "All").size)
        assertEquals(
            listOf("1", "3"),
            AerodockMemory.filterEntries(entries, "School").map { it.id }
        )
        assertTrue(AerodockMemory.filterEntries(entries, "Work").isEmpty())
    }

    @Test
    fun memory_promptBlockEnabledOnlyAndCapped() {
        val entries = listOf(
            MemoryEntry("1", "Enabled fact one", "General", true, 1L),
            MemoryEntry("2", "Disabled secret fact", "General", false, 2L),
            MemoryEntry("3", "Enabled fact two", "Project", true, 3L)
        )
        val block = AerodockMemory.promptBlockFor(entries)
        assertNotNull(block)
        assertTrue(block!!.contains("Enabled fact one"))
        assertTrue(block.contains("[Project] Enabled fact two"))
        assertFalse(block.contains("Disabled secret fact"))

        assertNull(
            AerodockMemory.promptBlockFor(
                listOf(MemoryEntry("9", "Off", "General", false, 1L))
            )
        )

        val many = (1..50).map {
            MemoryEntry("$it", "Fact number $it " + "detail ".repeat(8), "General", true, it.toLong())
        }
        val capped = AerodockMemory.promptBlockFor(many, maxChars = 400)
        assertNotNull(capped)
        assertTrue(capped!!.length <= 400)
        // Whole lines only: no truncated fact at the end.
        assertTrue(capped.lines().drop(1).all { it.startsWith("- [General] Fact number") })
    }

    // ---------- Forking ----------

    private fun conversation(id: String, parent: String? = null) = ConversationEntity(
        id = id,
        title = "Chat $id",
        providerInstanceId = "provider-1",
        modelId = "model-1",
        parentConversationId = parent,
        createdAt = 10L,
        updatedAt = 10L
    )

    private fun message(id: String, conv: String, at: Long, group: String? = null) =
        MessageEntity(
            id = id,
            conversationId = conv,
            role = "USER",
            content = "Message $id",
            providerInstanceId = "provider-1",
            modelId = "model-1",
            comparisonGroupId = group,
            isStreaming = true,
            createdAt = at
        )

    @Test
    fun fork_copiesInclusivelyWithLineageAndFreshIds() {
        val source = conversation("src")
        val messages = listOf(
            message("m1", "src", 100L),
            message("m2", "src", 200L, group = "g1"),
            message("m3", "src", 300L, group = "g1"),
            message("m4", "src", 400L)
        )
        var counter = 0
        val plan = ConversationFork.planFork(
            source = source,
            messages = messages,
            messageId = "m3",
            newConversationId = "fork-1",
            now = 999L,
            newMessageId = { "new-${++counter}" },
            newGroupId = { "new-group" }
        )
        assertNotNull(plan)
        plan!!
        assertEquals("src", plan.conversation.parentConversationId)
        assertEquals("m3", plan.conversation.forkedFromMessageId)
        assertEquals("Chat src (fork)", plan.conversation.title)
        assertEquals(999L, plan.conversation.createdAt)
        // Inclusive: m1..m3 copied, m4 left behind.
        assertEquals(3, plan.messages.size)
        assertTrue(plan.messages.all { it.conversationId == "fork-1" })
        assertTrue(plan.messages.none { it.id in setOf("m1", "m2", "m3", "m4") })
        assertTrue(plan.messages.none { it.isStreaming })
        // Compare group remapped, shared by the two copied rows.
        assertEquals(
            listOf(null, "new-group", "new-group"),
            plan.messages.map { it.comparisonGroupId }
        )
        assertEquals(setOf("m1", "m2", "m3"), plan.messageIdMap.keys)
    }

    @Test
    fun fork_unknownMessageReturnsNull() {
        val plan = ConversationFork.planFork(
            source = conversation("src"),
            messages = listOf(message("m1", "src", 100L)),
            messageId = "missing",
            newConversationId = "fork-1",
            now = 999L,
            newMessageId = { "new-$it" }
        )
        assertNull(plan)
    }

    @Test
    fun fork_ofForkKeepsTitleAndAncestryChain() {
        val root = conversation("root")
        val child = conversation("child", parent = "root")
            .copy(title = "Chat root (fork)", forkedFromMessageId = "m1")
        val grandchild = conversation("grandchild", parent = "child")
        val all = listOf(root, child, grandchild)

        assertEquals(
            listOf("root", "child"),
            ConversationFork.ancestry(grandchild, all).map { it.id }
        )
        assertTrue(ConversationFork.ancestry(root, all).isEmpty())
        // Deleted parent: chain stops instead of crashing.
        val orphan = conversation("orphan", parent = "gone")
        assertTrue(ConversationFork.ancestry(orphan, all).isEmpty())

        var counter = 0
        val plan = ConversationFork.planFork(
            source = child,
            messages = listOf(message("m1", "child", 100L)),
            messageId = "m1",
            newConversationId = "fork-2",
            now = 999L,
            newMessageId = { "new-${++counter}" }
        )
        assertEquals("Chat root (fork)", plan!!.conversation.title)
        assertEquals("child", plan.conversation.parentConversationId)
    }
}
