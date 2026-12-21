package com.example

import com.example.data.artifact.ArtifactExtractor
import com.example.data.artifact.ArtifactKind
import com.example.data.artifact.CsvParser
import com.example.data.artifact.JsonPrettyPrinter
import com.example.data.local.McpApprovalMode
import com.example.data.local.McpServerEntity
import com.example.data.local.McpToolEntity
import com.example.data.local.McpTransportType
import com.example.data.mcp.McpDryRunLogJson
import com.example.data.mcp.McpDryRunLogStore
import com.example.data.mcp.McpDryRunOutcome
import com.example.data.mcp.McpDryRunSandbox
import com.example.data.mcp.ToolApprovalChoice
import com.example.data.mcp.ToolExecutionGate
import com.example.data.provider.ModelPriceTable
import com.example.data.workflow.BuiltInWorkflows
import com.example.data.workflow.WorkflowDefinition
import com.example.data.workflow.WorkflowDefinitionJson
import com.example.data.workflow.WorkflowDefinitionStore
import com.example.data.workflow.WorkflowExecutor
import com.example.data.workflow.WorkflowGraph
import com.example.data.workflow.WorkflowRunState
import com.example.data.workflow.WorkflowStepDefinition
import com.example.data.workflow.WorkflowStepResult
import com.example.data.workflow.WorkflowStepRunner
import com.example.data.workflow.WorkflowStepStatus
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Part 2 coverage: workflow graph/totals/execution, MCP dry-run policy and
 * JSON validation, and artifact extraction/CSV parsing. All local logic —
 * the provider is a fake runner, so nothing here touches the network.
 *
 * Robolectric runner required: the code under test uses org.json, which is
 * a throwing stub ("Stub!") in plain JVM unit tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AerodockPart2WorkflowArtifactTest {

    private fun chainDefinition() = WorkflowDefinition(
        id = "wf_chain",
        name = "Chain",
        description = "Three steps in a line",
        category = "Test",
        steps = listOf(
            WorkflowStepDefinition("a", "Researcher", "Research {{input}}"),
            WorkflowStepDefinition(
                "b", "Checker", "Check: {{upstream}} (topic {{input}})",
                parentStepId = "a", dependsOn = listOf("a")
            ),
            WorkflowStepDefinition(
                "c", "Writer", "Write it up.",
                parentStepId = "b", dependsOn = listOf("b")
            )
        )
    )

    // ------------------------------------------------------------------
    // Workflow graph
    // ------------------------------------------------------------------

    @Test
    fun layers_putDependentsInLaterLayersAndParallelStepsTogether() {
        val definition = WorkflowDefinition(
            id = "wf_fan",
            name = "Fan",
            description = "",
            category = "Test",
            steps = listOf(
                WorkflowStepDefinition("root", "Planner", "Plan {{input}}"),
                WorkflowStepDefinition("html", "HTML", "Page", parentStepId = "root", dependsOn = listOf("root")),
                WorkflowStepDefinition("csv", "CSV", "Table", parentStepId = "root", dependsOn = listOf("root")),
                WorkflowStepDefinition(
                    "join", "Joiner", "Join",
                    dependsOn = listOf("html", "csv")
                )
            )
        )
        val layers = WorkflowGraph.layers(definition)
        assertNotNull(layers)
        assertEquals(listOf("root"), layers!![0].map { it.id })
        assertEquals(listOf("html", "csv"), layers[1].map { it.id })
        assertEquals(listOf("join"), layers[2].map { it.id })
        assertEquals(1, WorkflowGraph.layerIndexByStepId(definition)["csv"])
    }

    @Test
    fun layers_returnNullOnCycleAndValidateExplainsIt() {
        val cyclic = WorkflowDefinition(
            id = "wf_cycle",
            name = "Cycle",
            description = "",
            category = "Test",
            steps = listOf(
                WorkflowStepDefinition("a", "A", "a", dependsOn = listOf("b")),
                WorkflowStepDefinition("b", "B", "b", dependsOn = listOf("a"))
            )
        )
        assertNull(WorkflowGraph.layers(cyclic))
        assertTrue(WorkflowGraph.validate(cyclic).any { it.contains("cycle", ignoreCase = true) })
    }

    @Test
    fun validate_flagsMissingDepsDuplicatesAndBlankPrompts() {
        val broken = WorkflowDefinition(
            id = "wf_broken",
            name = "",
            description = "",
            category = "Test",
            steps = listOf(
                WorkflowStepDefinition("a", "A", ""),
                WorkflowStepDefinition("a", "A2", "x", dependsOn = listOf("ghost"))
            )
        )
        val problems = WorkflowGraph.validate(broken)
        assertTrue(problems.any { it.contains("name", ignoreCase = true) })
        assertTrue(problems.any { it.contains("unique", ignoreCase = true) })
        assertTrue(problems.any { it.contains("ghost") })
        assertTrue(problems.any { it.contains("empty prompt", ignoreCase = true) })
    }

    @Test
    fun renderPrompt_fillsInputAndUpstreamAndAppendsWhenPlaceholderMissing() {
        val definition = chainDefinition()
        val checker = definition.stepById("b")!!
        val rendered = WorkflowGraph.renderPrompt(
            definition, checker, "monsoons", mapOf("a" to "fact one")
        )
        assertEquals("Check: [Researcher]\nfact one (topic monsoons)", rendered)

        // Writer template has no {{upstream}}: upstream output is appended.
        val writer = definition.stepById("c")!!
        val appended = WorkflowGraph.renderPrompt(
            definition, writer, "monsoons", mapOf("b" to "all supported")
        )
        assertTrue(appended.startsWith("Write it up."))
        assertTrue(appended.contains("Upstream outputs:"))
        assertTrue(appended.contains("[Checker]\nall supported"))
    }

    @Test
    fun builtInTemplates_areValidAndShapedAsSpecified() {
        assertEquals(2, BuiltInWorkflows.all.size)
        BuiltInWorkflows.all.forEach { definition ->
            assertTrue(definition.isBuiltIn)
            assertEquals(emptyList<String>(), WorkflowGraph.validate(definition))
        }
        val research = BuiltInWorkflows.all.first { it.id.contains("research") }
        assertEquals(listOf("Researcher", "Fact-Checker", "Summarizer"), research.steps.map { it.role })
        val spec = BuiltInWorkflows.all.first { it.id.contains("spec") }
        val layers = WorkflowGraph.layers(spec)!!
        // HTML and CSV builders share a layer (parallel) after the planner.
        assertEquals(2, layers[1].size)
    }

    @Test
    fun workflowJson_roundTripsAndStorePersistsCustomOnly() {
        val definition = chainDefinition()
        val decoded = WorkflowDefinitionJson.decodeList(
            WorkflowDefinitionJson.encodeList(listOf(definition))
        )
        assertEquals(listOf(definition), decoded)
        assertEquals(emptyList<WorkflowDefinition>(), WorkflowDefinitionJson.decodeList("not json"))

        val file = File.createTempFile("workflows", ".json")
        try {
            val store = WorkflowDefinitionStore(file)
            assertEquals(BuiltInWorkflows.all.size, store.loadAll().size)
            store.upsert(definition)
            val reloaded = WorkflowDefinitionStore(file).loadAll()
            assertEquals(BuiltInWorkflows.all.size + 1, reloaded.size)
            assertEquals(definition, reloaded.last())
            store.delete(definition.id)
            assertEquals(BuiltInWorkflows.all.size, store.loadAll().size)
        } finally {
            file.delete()
        }
    }

    // ------------------------------------------------------------------
    // Workflow execution + totals
    // ------------------------------------------------------------------

    private class FakeRunner(
        val failRoles: MutableSet<String> = mutableSetOf()
    ) : WorkflowStepRunner {
        val prompts = mutableListOf<Pair<String, String>>()
        override suspend fun runStep(role: String, prompt: String): WorkflowStepResult {
            prompts += role to prompt
            if (role in failRoles) throw IllegalStateException("429 too many requests")
            return WorkflowStepResult(
                text = "$role output",
                modelId = "gpt-4o-mini",
                inputTokens = 100,
                outputTokens = 50
            )
        }
    }

    @Test
    fun execute_feedsUpstreamDownstreamAndTotalsTokensAndCost() = runBlocking {
        val runner = FakeRunner()
        val updates = mutableListOf<WorkflowRunState>()
        val final = WorkflowExecutor(runner).execute(chainDefinition(), "monsoons") { updates += it }

        assertFalse(final.isRunning)
        assertEquals(3, final.completedCount)
        assertEquals(0, final.errorCount)
        assertEquals(300, final.totalInputTokens)
        assertEquals(150, final.totalOutputTokens)
        val expectedStepCost = ModelPriceTable.calculateCostUsd("gpt-4o-mini", 100, 50)
        assertEquals(expectedStepCost * 3, final.totalCostUsd, 1e-12)
        final.steps.forEach { step ->
            assertEquals(WorkflowStepStatus.COMPLETED, step.status)
            assertEquals(1, step.attempts)
            assertEquals(expectedStepCost, step.costUsd, 1e-12)
            assertFalse(step.tokensEstimated)
        }
        // Downstream prompt really contained the upstream output.
        val checkerPrompt = runner.prompts.first { it.first == "Checker" }.second
        assertTrue(checkerPrompt.contains("Researcher output"))
        val writerPrompt = runner.prompts.first { it.first == "Writer" }.second
        assertTrue(writerPrompt.contains("Checker output"))
        // UI saw RUNNING before COMPLETED.
        assertTrue(updates.any { state ->
            state.steps.any { it.status == WorkflowStepStatus.RUNNING }
        })
    }

    @Test
    fun execute_errorIsPlainAndDependentsStayQueuedThenRetryRecovers() = runBlocking {
        val runner = FakeRunner(failRoles = mutableSetOf("Checker"))
        val executor = WorkflowExecutor(runner)
        val failed = executor.execute(chainDefinition(), "monsoons") {}

        val checker = failed.step("b")!!
        assertEquals(WorkflowStepStatus.ERROR, checker.status)
        // FriendlyErrorMapper plain language, not the raw "429" dump alone.
        assertTrue(checker.errorMessage!!.contains("Too Many Requests"))
        val writer = failed.step("c")!!
        assertEquals(WorkflowStepStatus.QUEUED, writer.status)
        assertTrue(writer.note!!.contains("Checker"))
        assertEquals(1, failed.errorCount)

        runner.failRoles.clear()
        val retried = executor.retryStep(chainDefinition(), failed, "b") {}
        val checkerAfter = retried.step("b")!!
        assertEquals(WorkflowStepStatus.COMPLETED, checkerAfter.status)
        assertEquals(2, checkerAfter.attempts)
        assertNull(checkerAfter.errorMessage)
        // Downstream was not auto-run by the retry.
        assertEquals(WorkflowStepStatus.QUEUED, retried.step("c")!!.status)

        val writerRetried = executor.retryStep(chainDefinition(), retried, "c") {}
        assertEquals(WorkflowStepStatus.COMPLETED, writerRetried.step("c")!!.status)
        assertEquals(3, writerRetried.completedCount)
    }

    @Test
    fun execute_estimatesTokensWhenProviderReportsNone() = runBlocking {
        val runner = object : WorkflowStepRunner {
            override suspend fun runStep(role: String, prompt: String) =
                WorkflowStepResult(text = "short reply", modelId = "some-model")
        }
        val single = WorkflowDefinition(
            id = "wf_one", name = "One", description = "", category = "Test",
            steps = listOf(WorkflowStepDefinition("only", "Solo", "Say hi about {{input}}"))
        )
        val final = WorkflowExecutor(runner).execute(single, "rain") {}
        val step = final.step("only")!!
        assertTrue(step.tokensEstimated)
        assertTrue(final.hasEstimatedTokens)
        assertTrue(step.inputTokens > 0 && step.outputTokens > 0)
        assertTrue(step.costUsd > 0.0)
    }

    // ------------------------------------------------------------------
    // MCP dry-run policy + JSON validation
    // ------------------------------------------------------------------

    private val server = McpServerEntity(
        id = "srv1", name = "GitHub", url = "https://api.githubcopilot.com/mcp/",
        transport = McpTransportType.STREAMABLE_HTTP.name,
        approvalMode = McpApprovalMode.ASK_EVERY_TIME.name,
        isEnabled = true
    )
    private val readTool = McpToolEntity(
        id = "srv1:get_repo", serverId = "srv1", serverName = "GitHub",
        toolName = "get_repo", description = "Read a repo",
        inputSchemaJson = """{"type":"object","properties":{"owner":{"type":"string"},"limit":{"type":"integer"}},"required":["owner"]}""",
        isReadOnlyHint = true, isEnabled = true
    )
    private val writeTool = readTool.copy(
        id = "srv1:create_issue", toolName = "create_issue", isReadOnlyHint = false
    )

    @Test
    fun dryRunGate_mapsAlwaysAskNever() {
        assertEquals(ToolExecutionGate.AUTO_RUN, McpDryRunSandbox.gateForChoice(ToolApprovalChoice.ALWAYS))
        assertEquals(ToolExecutionGate.ASK_USER, McpDryRunSandbox.gateForChoice(ToolApprovalChoice.ASK))
        assertEquals(ToolExecutionGate.BLOCK, McpDryRunSandbox.gateForChoice(ToolApprovalChoice.NEVER))
        assertEquals(ToolApprovalChoice.NEVER, McpDryRunSandbox.choiceForGate(ToolExecutionGate.BLOCK))
    }

    @Test
    fun dryRunGate_disabledOrNeverBlocksAndWriteToolDefaultsToAsk() {
        // Explicit NEVER blocks even a read-only tool.
        assertEquals(
            ToolExecutionGate.BLOCK,
            McpDryRunSandbox.gateForTool(
                readTool, server,
                perToolPolicies = mapOf(readTool.id to ToolApprovalChoice.NEVER)
            )
        )
        // Disabled connector blocks even with ALWAYS stored.
        assertEquals(
            ToolExecutionGate.BLOCK,
            McpDryRunSandbox.gateForTool(
                readTool, server.copy(isEnabled = false),
                perToolPolicies = mapOf(readTool.id to ToolApprovalChoice.ALWAYS)
            )
        )
        // Write tool with connector default ALWAYS still asks unless confirmed.
        assertEquals(
            ToolExecutionGate.ASK_USER,
            McpDryRunSandbox.gateForTool(
                writeTool, server,
                connectorDefaultPolicies = mapOf(server.id to ToolApprovalChoice.ALWAYS)
            )
        )
        assertEquals(
            ToolExecutionGate.AUTO_RUN,
            McpDryRunSandbox.gateForTool(
                writeTool, server,
                connectorDefaultPolicies = mapOf(server.id to ToolApprovalChoice.ALWAYS),
                confirmedWriteAlwaysToolIds = setOf(writeTool.id)
            )
        )
    }

    @Test
    fun validateArguments_checksSyntaxRequiredAndTypes() {
        val schema = readTool.inputSchemaJson
        assertTrue(McpDryRunSandbox.validateArguments("""{"owner":"farhan"}""", schema).isValid)
        assertTrue(
            McpDryRunSandbox.validateArguments("""{"owner":"farhan","limit":5}""", schema).isValid
        )

        val notJson = McpDryRunSandbox.validateArguments("{owner: farhan}", schema)
        assertFalse(notJson.isValid)
        assertTrue(notJson.errorMessage!!.contains("Not valid JSON"))

        val missing = McpDryRunSandbox.validateArguments("""{"limit":5}""", schema)
        assertFalse(missing.isValid)
        assertTrue(missing.errorMessage!!.contains("owner"))

        val wrongType = McpDryRunSandbox.validateArguments(
            """{"owner":"farhan","limit":"five"}""", schema
        )
        assertFalse(wrongType.isValid)
        assertTrue(wrongType.errorMessage!!.contains("limit"))
        assertTrue(wrongType.errorMessage!!.contains("integer"))

        assertFalse(McpDryRunSandbox.validateArguments("", schema).isValid)
        assertFalse(McpDryRunSandbox.validateArguments("[1,2]", schema).isValid)
        // No schema: any JSON object passes, pretty form is returned.
        val noSchema = McpDryRunSandbox.validateArguments("""{"a":1}""")
        assertTrue(noSchema.isValid)
        assertTrue(noSchema.prettyJson!!.contains("\"a\""))
    }

    @Test
    fun skeletonAndPreview_areLabelledSimulated() {
        val skeleton = McpDryRunSandbox.skeletonArgumentsJson(readTool.inputSchemaJson)
        assertTrue(skeleton.contains("\"owner\""))
        assertTrue(skeleton.contains("\"limit\""))
        assertEquals("{}", McpDryRunSandbox.skeletonArgumentsJson(""))

        val preview = McpDryRunSandbox.buildPreviewResultJson(
            "GitHub", "get_repo", """{"owner":"farhan"}"""
        )
        assertTrue(preview.contains("\"dryRunSimulated\": true"))
        assertTrue(preview.contains("NOT called"))
        assertTrue(preview.contains("farhan"))
    }

    @Test
    fun dryRunLog_persistsAndAlwaysReadsBackSimulated() {
        val file = File.createTempFile("dryrun", ".json")
        try {
            val store = McpDryRunLogStore(file)
            val blocked = McpDryRunSandbox.newLogEntry(
                server, readTool, ToolApprovalChoice.NEVER,
                McpDryRunOutcome.BLOCKED, "{}", "Blocked by policy.", timestampMs = 1000L
            )
            store.append(blocked)
            val approved = McpDryRunSandbox.newLogEntry(
                server, readTool, ToolApprovalChoice.ASK,
                McpDryRunOutcome.APPROVED_PREVIEW, "{}", "Preview simulated.", timestampMs = 2000L
            )
            val all = store.append(approved)
            assertEquals(2, all.size)
            assertEquals(McpDryRunOutcome.APPROVED_PREVIEW, all.first().outcome) // newest first

            val reloaded = McpDryRunLogStore(file).load()
            assertEquals(2, reloaded.size)
            assertTrue(reloaded.all { it.dryRunSimulated })

            // Even a tampered stored flag reads back as simulated.
            val tampered = McpDryRunLogJson.encode(blocked).put("dryRunSimulated", false)
            assertTrue(McpDryRunLogJson.decode(tampered)!!.dryRunSimulated)

            assertEquals(emptyList<Any>(), store.clear())
            assertEquals(0, McpDryRunLogStore(file).load().size)
        } finally {
            file.delete()
        }
    }

    // ------------------------------------------------------------------
    // Artifact extraction + CSV
    // ------------------------------------------------------------------

    @Test
    fun extract_findsEveryFencedKindAndIgnoresProseAndUnclosedFences() {
        val markdown = """
            Here is the page:
            ```html
            <html><head><title>My Page</title></head><body>Hi</body></html>
            ```
            And data:
            ```csv
            name,score
            Ana,10
            ```
            ```json
            {"ok": true}
            ```
            ```svg
            <svg xmlns="http://www.w3.org/2000/svg"><rect width="10" height="10"/></svg>
            ```
            ```markdown
            # Notes
            hello
            ```
            ```kotlin
            fun main() {}
            ```
            Inline `code` is not an artifact.
            ```html
            <p>still streaming, no closing fence
        """.trimIndent()

        val artifacts = ArtifactExtractor.extract(markdown)
        assertEquals(
            listOf(
                ArtifactKind.HTML, ArtifactKind.CSV, ArtifactKind.JSON,
                ArtifactKind.SVG, ArtifactKind.MARKDOWN, ArtifactKind.CODE
            ),
            artifacts.map { it.kind }
        )
        assertEquals("My Page", artifacts[0].title)
        assertEquals("my-page.html", artifacts[0].suggestedFileName)
        assertEquals("text/csv", artifacts[1].mimeType)
        assertEquals("kt", artifacts[5].fileExtension)
        assertTrue(artifacts[5].content.contains("fun main()"))
        assertEquals(emptyList<Any>(), ArtifactExtractor.extract("no fences here"))
        assertEquals(emptyList<Any>(), ArtifactExtractor.extract(""))
    }

    @Test
    fun extract_sniffsUnlabelledSvgAndHtml() {
        val svg = ArtifactExtractor.extract("```\n<svg><circle r=\"4\"/></svg>\n```")
        assertEquals(ArtifactKind.SVG, svg.single().kind)
        val html = ArtifactExtractor.extract("```\n<!DOCTYPE html><html></html>\n```")
        assertEquals(ArtifactKind.HTML, html.single().kind)
        val code = ArtifactExtractor.extract("```\nplain text block\n```")
        assertEquals(ArtifactKind.CODE, code.single().kind)
    }

    @Test
    fun csvParser_handlesQuotesCommasCrlfAndEmbeddedNewlines() {
        val csv = "name,note,score\r\n\"Ana, A.\",\"said \"\"hi\"\"\",10\r\nBen,\"line one\nline two\",7\n"
        val rows = CsvParser.parse(csv)
        assertEquals(3, rows.size)
        assertEquals(listOf("name", "note", "score"), rows[0])
        assertEquals(listOf("Ana, A.", "said \"hi\"", "10"), rows[1])
        assertEquals(listOf("Ben", "line one\nline two", "7"), rows[2])

        assertEquals(emptyList<Any>(), CsvParser.parse(""))
        assertEquals(listOf(listOf("a", "b"), listOf("1")), CsvParser.parse("a,b\n1\n"))
    }

    @Test
    fun jsonPrettyPrinter_prettyPrintsValidAndFlagsInvalid() {
        val valid = JsonPrettyPrinter.prettyPrint("""{"a":1,"b":[2,3]}""")
        assertTrue(valid.isValid)
        assertTrue(valid.text.contains("\n"))
        assertTrue(valid.text.contains("\"a\": 1"))

        val invalid = JsonPrettyPrinter.prettyPrint("{a:1}")
        assertFalse(invalid.isValid)
        assertEquals("{a:1}", invalid.text)

        assertFalse(JsonPrettyPrinter.prettyPrint("42").isValid)
        assertTrue(JsonPrettyPrinter.prettyPrint("[1,2]").isValid)
    }
}
