package com.example.data.workflow

import com.example.data.local.ProviderInstanceEntity
import com.example.data.provider.ChatCompletionRequest
import com.example.data.provider.ChatMessagePayload
import com.example.data.provider.ChatStreamEvent
import com.example.data.provider.FriendlyErrorMapper
import com.example.data.provider.ModelPriceTable
import com.example.data.repository.OmniRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Live state of one step in a workflow run. */
enum class WorkflowStepStatus { QUEUED, RUNNING, COMPLETED, ERROR }

/**
 * Everything the graph UI shows for one step: status, attempt count, measured
 * latency, token counts (provider-reported, or estimated from text when the
 * provider sent no usage — [tokensEstimated] says which), and the USD cost
 * from [ModelPriceTable]. [errorMessage] is always a plain sentence from
 * [FriendlyErrorMapper], never a raw stack trace.
 */
data class WorkflowStepRun(
    val stepId: String,
    val role: String,
    val status: WorkflowStepStatus = WorkflowStepStatus.QUEUED,
    val attempts: Int = 0,
    val latencyMs: Long = 0L,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0,
    val tokensEstimated: Boolean = false,
    val costUsd: Double = 0.0,
    val output: String = "",
    val errorMessage: String? = null,
    val note: String? = null,
    val modelId: String = ""
) {
    val totalTokens: Int get() = inputTokens + outputTokens
}

/** Immutable snapshot of a whole run; totals are derived, never stored twice. */
data class WorkflowRunState(
    val definitionId: String,
    val input: String,
    val steps: List<WorkflowStepRun>,
    val isRunning: Boolean = false,
    val modelId: String = ""
) {
    fun step(stepId: String): WorkflowStepRun? = steps.firstOrNull { it.stepId == stepId }

    val totalInputTokens: Int get() = steps.sumOf { it.inputTokens }
    val totalOutputTokens: Int get() = steps.sumOf { it.outputTokens }
    val totalTokens: Int get() = totalInputTokens + totalOutputTokens
    val totalCostUsd: Double get() = steps.sumOf { it.costUsd }
    /** Sum of measured step latencies (parallel steps overlap in wall time). */
    val totalStepLatencyMs: Long get() = steps.sumOf { it.latencyMs }
    val hasEstimatedTokens: Boolean get() = steps.any { it.tokensEstimated }
    val completedCount: Int get() = steps.count { it.status == WorkflowStepStatus.COMPLETED }
    val errorCount: Int get() = steps.count { it.status == WorkflowStepStatus.ERROR }

    fun withStep(updated: WorkflowStepRun): WorkflowRunState =
        copy(steps = steps.map { if (it.stepId == updated.stepId) updated else it })

    companion object {
        fun queued(definition: WorkflowDefinition, input: String, modelId: String = ""): WorkflowRunState =
            WorkflowRunState(
                definitionId = definition.id,
                input = input,
                steps = definition.steps.map { WorkflowStepRun(stepId = it.id, role = it.role) },
                modelId = modelId
            )
    }
}

/** Raw result of one sub-agent call, before costing. */
data class WorkflowStepResult(
    val text: String,
    val modelId: String,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val cachedInputTokens: Int = 0
)

/**
 * The seam between the workflow engine and a model provider. The production
 * implementation is [OmniRepositoryWorkflowStepRunner]; tests use a fake.
 * Implementations throw on failure — the executor maps the error to plain
 * language and marks the step ERROR.
 */
interface WorkflowStepRunner {
    suspend fun runStep(role: String, prompt: String): WorkflowStepResult
}

/**
 * Runs a [WorkflowDefinition] layer by layer (steps in one layer run in
 * parallel), feeding upstream outputs into downstream prompts. A failed step
 * stops its dependents: they stay QUEUED with a note saying which upstream
 * step failed, and can be run once that step is retried successfully.
 *
 * [onUpdate] receives a fresh [WorkflowRunState] after every change so the
 * UI can render the live graph.
 */
class WorkflowExecutor(private val runner: WorkflowStepRunner) {

    suspend fun execute(
        definition: WorkflowDefinition,
        input: String,
        onUpdate: (WorkflowRunState) -> Unit
    ): WorkflowRunState {
        val layers = WorkflowGraph.layers(definition)
            ?: throw IllegalArgumentException(
                WorkflowGraph.validate(definition).firstOrNull()
                    ?: "This workflow cannot run — check its steps."
            )
        var state = WorkflowRunState.queued(definition, input).copy(isRunning = true)
        onUpdate(state)

        for (layer in layers) {
            val runnable = mutableListOf<WorkflowStepDefinition>()
            for (step in layer) {
                val failedDep = step.effectiveDependsOn.firstOrNull { depId ->
                    state.step(depId)?.status != WorkflowStepStatus.COMPLETED
                }
                if (failedDep == null) {
                    runnable += step
                } else {
                    val depRole = definition.stepById(failedDep)?.role ?: failedDep
                    val current = state.step(step.id) ?: continue
                    state = state.withStep(
                        current.copy(note = "Waiting — upstream step \"$depRole\" did not complete.")
                    )
                    onUpdate(state)
                }
            }
            if (runnable.isEmpty()) continue

            // Mark the whole layer RUNNING first so the graph shows it at once.
            for (step in runnable) {
                val current = state.step(step.id) ?: continue
                state = state.withStep(
                    current.copy(
                        status = WorkflowStepStatus.RUNNING,
                        attempts = current.attempts + 1,
                        errorMessage = null,
                        note = null
                    )
                )
            }
            onUpdate(state)

            val outputsSoFar = state.steps
                .filter { it.status == WorkflowStepStatus.COMPLETED }
                .associate { it.stepId to it.output }
            val results = coroutineScope {
                runnable.map { step ->
                    async {
                        runOneStep(definition, step, input, outputsSoFar, state.step(step.id))
                    }
                }.map { it.await() }
            }
            for (result in results) {
                state = state.withStep(result)
                if (result.modelId.isNotBlank()) state = state.copy(modelId = result.modelId)
                onUpdate(state)
            }
        }

        state = state.copy(isRunning = false)
        onUpdate(state)
        return state
    }

    /**
     * Re-runs exactly one step of an existing run (the "Retry This Step"
     * button), reusing the stored upstream outputs. Downstream steps are not
     * re-run automatically — their existing output may now be stale, which
     * the UI says out loud.
     */
    suspend fun retryStep(
        definition: WorkflowDefinition,
        previous: WorkflowRunState,
        stepId: String,
        onUpdate: (WorkflowRunState) -> Unit
    ): WorkflowRunState {
        val step = definition.stepById(stepId)
            ?: throw IllegalArgumentException("That step no longer exists in this workflow.")
        val previousRun = previous.step(stepId)
            ?: throw IllegalArgumentException("That step has not run yet.")
        val missingDep = step.effectiveDependsOn.firstOrNull { depId ->
            previous.step(depId)?.status != WorkflowStepStatus.COMPLETED
        }
        if (missingDep != null) {
            val depRole = definition.stepById(missingDep)?.role ?: missingDep
            val blocked = previous.withStep(
                previousRun.copy(note = "Retry the upstream step \"$depRole\" first — it has not completed.")
            )
            onUpdate(blocked)
            return blocked
        }

        var state = previous.copy(isRunning = true).withStep(
            previousRun.copy(
                status = WorkflowStepStatus.RUNNING,
                attempts = previousRun.attempts + 1,
                errorMessage = null,
                note = null
            )
        )
        onUpdate(state)

        val outputsSoFar = state.steps
            .filter { it.status == WorkflowStepStatus.COMPLETED && it.stepId != stepId }
            .associate { it.stepId to it.output }
        val result = runOneStep(definition, step, state.input, outputsSoFar, state.step(stepId))
        state = state.withStep(result).copy(isRunning = false)
        onUpdate(state)
        return state
    }

    private suspend fun runOneStep(
        definition: WorkflowDefinition,
        step: WorkflowStepDefinition,
        input: String,
        upstreamOutputs: Map<String, String>,
        current: WorkflowStepRun?
    ): WorkflowStepRun {
        val base = current ?: WorkflowStepRun(stepId = step.id, role = step.role, attempts = 1)
        val prompt = WorkflowGraph.renderPrompt(definition, step, input, upstreamOutputs)
        val startedAt = System.currentTimeMillis()
        return try {
            val result = runner.runStep(step.role, prompt)
            val latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val reportedIn = result.inputTokens
            val reportedOut = result.outputTokens
            val estimated = reportedIn == null || reportedOut == null
            val inputTokens = reportedIn ?: ModelPriceTable.estimateTokensFromText(prompt)
            val outputTokens = reportedOut ?: ModelPriceTable.estimateTokensFromText(result.text)
            base.copy(
                status = WorkflowStepStatus.COMPLETED,
                latencyMs = latencyMs,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                cachedInputTokens = result.cachedInputTokens,
                tokensEstimated = estimated,
                costUsd = ModelPriceTable.calculateCostUsd(
                    modelId = result.modelId,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    cachedInputTokens = result.cachedInputTokens
                ),
                output = result.text,
                modelId = result.modelId,
                errorMessage = null,
                note = null
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val friendly = FriendlyErrorMapper.map(
                rawMessage = error.message ?: error.javaClass.simpleName,
                providerName = step.role
            )
            base.copy(
                status = WorkflowStepStatus.ERROR,
                latencyMs = latencyMs,
                output = "",
                errorMessage = "${friendly.title}: ${friendly.cause} ${friendly.nextStep}",
                note = null
            )
        }
    }
}

/**
 * Production [WorkflowStepRunner]: each step is one chat completion through
 * [OmniRepository.streamChat] on the provider/model the user has selected,
 * using the API key already stored in the vault for that provider. Token
 * counts come from the provider's usage event when it sends one.
 */
class OmniRepositoryWorkflowStepRunner(
    private val repository: OmniRepository,
    private val provider: ProviderInstanceEntity,
    private val modelId: String
) : WorkflowStepRunner {

    override suspend fun runStep(role: String, prompt: String): WorkflowStepResult {
        val apiKey = repository.secretVault.getApiKey(provider.id)
        val request = ChatCompletionRequest(
            provider = provider,
            apiKey = apiKey,
            modelId = modelId,
            messages = listOf(ChatMessagePayload(role = "user", content = prompt)),
            systemPrompt = "You are the \"$role\" sub-agent in a multi-step workflow. " +
                "Do only your step's job and return the result directly, with no preamble about being an AI.",
            temperature = 0.7f,
            maxTokens = 4096,
            topP = 1.0f
        )
        val text = StringBuilder()
        var inputTokens: Int? = null
        var outputTokens: Int? = null
        var cachedInputTokens = 0
        repository.streamChat(request).collect { event ->
            when (event) {
                is ChatStreamEvent.Delta -> text.append(event.textChunk)
                is ChatStreamEvent.Usage -> {
                    inputTokens = event.promptTokens
                    outputTokens = event.completionTokens
                    cachedInputTokens = event.cachedInputTokens
                }
                is ChatStreamEvent.Error -> throw IllegalStateException(
                    "${event.error.title}: ${event.error.message}"
                )
                is ChatStreamEvent.ToolCall -> Unit // workflows run without tools
                ChatStreamEvent.Done -> Unit
            }
        }
        val output = text.toString().trim()
        if (output.isEmpty()) {
            throw IllegalStateException("The provider returned an empty reply for this step.")
        }
        return WorkflowStepResult(
            text = output,
            modelId = modelId,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cachedInputTokens = cachedInputTokens
        )
    }
}
