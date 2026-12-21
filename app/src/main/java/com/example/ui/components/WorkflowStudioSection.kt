package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.ProviderInstanceEntity
import com.example.data.provider.ModelPriceTable
import com.example.data.repository.OmniRepository
import com.example.data.workflow.OmniRepositoryWorkflowStepRunner
import com.example.data.workflow.WorkflowDefinition
import com.example.data.workflow.WorkflowDefinitionStore
import com.example.data.workflow.WorkflowExecutor
import com.example.data.workflow.WorkflowGraph
import com.example.data.workflow.WorkflowRunState
import com.example.data.workflow.WorkflowStepDefinition
import com.example.data.workflow.WorkflowStepRun
import com.example.data.workflow.WorkflowStepStatus
import com.example.ui.theme.LocalAerodockExtraColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Workflow studio: built-in templates + custom workflows, a layered visual
 * sub-agent graph, and real execution on the selected provider through
 * [OmniRepository] (see [OmniRepositoryWorkflowStepRunner]).
 *
 * When no provider/model is wired in, the studio still lets the user browse
 * and build workflows, and says plainly why Run is unavailable instead of
 * pretending to execute.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkflowStudioSection(
    repository: OmniRepository? = null,
    provider: ProviderInstanceEntity? = null,
    modelId: String = "",
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { WorkflowDefinitionStore(context) }

    var definitions by remember { mutableStateOf<List<WorkflowDefinition>>(emptyList()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var inputText by remember { mutableStateOf("") }
    var runState by remember { mutableStateOf<WorkflowRunState?>(null) }
    var runJob by remember { mutableStateOf<Job?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<WorkflowDefinition?>(null) }

    LaunchedEffect(store) {
        val loaded = withContext(Dispatchers.IO) { store.loadAll() }
        definitions = loaded
        if (selectedId == null) selectedId = loaded.firstOrNull()?.id
    }

    val selected = definitions.firstOrNull { it.id == selectedId }
    val canRun = repository != null && provider != null && modelId.isNotBlank()
    val isRunning = runState?.isRunning == true

    fun executor(): WorkflowExecutor? {
        if (repository == null || provider == null || modelId.isBlank()) return null
        return WorkflowExecutor(
            OmniRepositoryWorkflowStepRunner(repository, provider, modelId)
        )
    }

    fun startRun() {
        val definition = selected ?: return
        val problems = WorkflowGraph.validate(definition)
        if (problems.isNotEmpty()) {
            statusMessage = problems.first()
            return
        }
        if (inputText.isBlank()) {
            statusMessage = "Type the workflow input first — it fills {{input}} in the step prompts."
            return
        }
        val exec = executor()
        if (exec == null) {
            statusMessage = "No provider/model is selected, so this cannot run yet. Pick one in chat first."
            return
        }
        statusMessage = null
        runJob?.cancel()
        runJob = scope.launch {
            try {
                exec.execute(definition, inputText.trim()) { state -> runState = state }
            } catch (cancelled: CancellationException) {
                runState = runState?.let { state ->
                    state.copy(
                        isRunning = false,
                        steps = state.steps.map { step ->
                            if (step.status == WorkflowStepStatus.RUNNING) {
                                step.copy(
                                    status = WorkflowStepStatus.ERROR,
                                    errorMessage = "Stopped by you before this step finished."
                                )
                            } else {
                                step
                            }
                        }
                    )
                }
                throw cancelled
            } catch (error: Exception) {
                statusMessage = error.message ?: "The workflow could not start."
                runState = runState?.copy(isRunning = false)
            }
        }
    }

    fun retryStep(stepId: String) {
        val definition = selected ?: return
        val previous = runState ?: return
        val exec = executor()
        if (exec == null) {
            statusMessage = "No provider/model is selected, so this step cannot retry yet."
            return
        }
        statusMessage = null
        runJob?.cancel()
        runJob = scope.launch {
            try {
                exec.retryStep(definition, previous, stepId) { state -> runState = state }
                statusMessage =
                    "Step retried. Downstream steps were not re-run — retry them too if they used the old output."
            } catch (cancelled: CancellationException) {
                runState = runState?.copy(isRunning = false)
                throw cancelled
            } catch (error: Exception) {
                statusMessage = error.message ?: "That step could not retry."
                runState = runState?.copy(isRunning = false)
            }
        }
    }

    MinimalCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("workflow_studio_section")
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = LucideIcons.GitBranch,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Sub-agent workflows",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (canRun) {
                            "Runs on ${provider?.displayName} · $modelId"
                        } else {
                            "Pick a provider and model in chat to run workflows."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MinimalChip(
                    label = "New workflow",
                    icon = LucideIcons.Plus,
                    onClick = {
                        editing = WorkflowDefinition(
                            id = "workflow_${UUID.randomUUID().toString().take(12)}",
                            name = "",
                            description = "",
                            category = "Custom",
                            steps = listOf(
                                WorkflowStepDefinition(
                                    id = "step_1",
                                    role = "",
                                    promptTemplate = "{{input}}"
                                )
                            )
                        )
                    },
                    modifier = Modifier.testTag("workflow_new_button")
                )
            }

            if (definitions.isEmpty()) {
                Text(
                    text = "Loading workflows…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    definitions.forEach { definition ->
                        MinimalChip(
                            label = definition.name,
                            selected = definition.id == selectedId,
                            onClick = {
                                selectedId = definition.id
                                if (runState?.definitionId != definition.id) runState = null
                                statusMessage = null
                            },
                            modifier = Modifier.testTag("workflow_chip_${definition.id}")
                        )
                    }
                }
            }

            selected?.let { definition ->
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = definition.description.ifBlank { "No description." },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "${definition.category} · ${definition.steps.size} steps" +
                            if (definition.isBuiltIn) " · built-in template" else " · your workflow",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        label = { Text("Workflow input (fills {{input}})") },
                        placeholder = { Text("Topic, spec, question…") },
                        colors = workflowTextFieldColors(),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp, max = 160.dp)
                            .testTag("workflow_input_field")
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (isRunning) {
                            MinimalButton(
                                text = "Stop",
                                icon = LucideIcons.Square,
                                filled = false,
                                onClick = { runJob?.cancel() },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("workflow_stop_button")
                            )
                        } else {
                            MinimalButton(
                                text = "Run workflow",
                                icon = LucideIcons.Play,
                                filled = true,
                                enabled = canRun,
                                onClick = { startRun() },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("workflow_run_button")
                            )
                        }
                        MinimalButton(
                            text = if (definition.isBuiltIn) "Copy to custom" else "Edit",
                            icon = LucideIcons.Edit,
                            filled = false,
                            onClick = {
                                editing = if (definition.isBuiltIn) {
                                    definition.copyAsCustom()
                                } else {
                                    definition
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("workflow_edit_button")
                        )
                    }
                    if (!canRun) {
                        Text(
                            text = "Run is off because no provider/model is selected here yet. " +
                                "Building and saving workflows still works.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    // Layered graph: one row per layer, arrows between layers.
                    WorkflowGraphView(
                        definition = definition,
                        runState = runState?.takeIf { it.definitionId == definition.id },
                        onRetryStep = { stepId -> retryStep(stepId) },
                        retryEnabled = canRun && !isRunning
                    )

                    runState?.takeIf { it.definitionId == definition.id }?.let { state ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                        Text(
                            text = "Totals: ${state.completedCount}/${state.steps.size} done" +
                                if (state.errorCount > 0) " · ${state.errorCount} failed" else "" +
                                " · ${state.totalInputTokens} in / ${state.totalOutputTokens} out tokens" +
                                if (state.hasEstimatedTokens) " (some estimated)" else "" +
                                " · ${formatLatency(state.totalStepLatencyMs)} step time" +
                                " · Cost: ${ModelPriceTable.formatEstimatedCost(state.totalCostUsd)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("workflow_run_totals")
                        )
                    }
                }
            }

            statusMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("workflow_status_message")
                )
            }
        }
    }

    editing?.let { draft ->
        WorkflowBuilderSheet(
            initial = draft,
            isExistingCustom = definitions.any { it.id == draft.id && !it.isBuiltIn },
            onDismiss = { editing = null },
            onSave = { saved ->
                scope.launch {
                    definitions = withContext(Dispatchers.IO) { store.upsert(saved) }
                    selectedId = saved.id
                    editing = null
                    statusMessage = "Saved \"${saved.name}\" on this device."
                }
            },
            onDelete = { definitionId ->
                scope.launch {
                    definitions = withContext(Dispatchers.IO) { store.delete(definitionId) }
                    if (selectedId == definitionId) {
                        selectedId = definitions.firstOrNull()?.id
                        runState = null
                    }
                    editing = null
                    statusMessage = "Workflow deleted."
                }
            }
        )
    }
}

/** Layered cards for a definition, with live run state when available. */
@Composable
private fun WorkflowGraphView(
    definition: WorkflowDefinition,
    runState: WorkflowRunState?,
    onRetryStep: (String) -> Unit,
    retryEnabled: Boolean
) {
    val layers = remember(definition) { WorkflowGraph.layers(definition) }
    if (layers == null) {
        Text(
            text = "This workflow has a dependency cycle, so it cannot run. Edit it and remove one link.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        layers.forEachIndexed { layerIndex, layer ->
            Text(
                text = "Layer ${layerIndex + 1}" +
                    if (layer.size > 1) " · ${layer.size} steps in parallel" else "",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
            ) {
                layer.forEach { step ->
                    WorkflowStepCard(
                        step = step,
                        run = runState?.step(step.id),
                        onRetry = { onRetryStep(step.id) },
                        retryEnabled = retryEnabled,
                        modifier = Modifier.width(if (layer.size > 1) 260.dp else 320.dp)
                    )
                }
            }
            if (layerIndex < layers.lastIndex) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = LucideIcons.ChevronDown,
                        contentDescription = "then",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkflowStepCard(
    step: WorkflowStepDefinition,
    run: WorkflowStepRun?,
    onRetry: () -> Unit,
    retryEnabled: Boolean,
    modifier: Modifier = Modifier
) {
    val status = run?.status ?: WorkflowStepStatus.QUEUED
    var outputExpanded by remember(step.id) { mutableStateOf(false) }
    val statusColor = workflowStatusColor(status)

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(18.dp))
            .padding(14.dp)
            .testTag("workflow_step_card_${step.id}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Text(
                text = step.role.ifBlank { step.id },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (status == WorkflowStepStatus.RUNNING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                text = status.name,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = statusColor
            )
        }

        if (step.effectiveDependsOn.isNotEmpty()) {
            Text(
                text = "After: ${step.effectiveDependsOn.joinToString()}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (run != null && (run.attempts > 0 || status != WorkflowStepStatus.QUEUED)) {
            Text(
                text = "Attempts ${run.attempts} · ${formatLatency(run.latencyMs)} · " +
                    "${run.inputTokens} in / ${run.outputTokens} out tokens" +
                    if (run.tokensEstimated) " (estimated)" else "" +
                    " · ${ModelPriceTable.formatEstimatedCost(run.costUsd)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        run?.note?.let { note ->
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (status == WorkflowStepStatus.ERROR) {
            Text(
                text = run?.errorMessage ?: "This step failed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
            MinimalButton(
                text = "Retry This Step",
                icon = LucideIcons.RefreshCw,
                filled = true,
                enabled = retryEnabled,
                onClick = onRetry,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("workflow_retry_step_${step.id}")
            )
        }

        if (!run?.output.isNullOrBlank()) {
            val output = run?.output.orEmpty()
            Text(
                text = output,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (outputExpanded) Int.MAX_VALUE else 6,
                overflow = TextOverflow.Ellipsis
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MinimalChip(
                    label = if (outputExpanded) "Show less" else "Show full output",
                    onClick = { outputExpanded = !outputExpanded }
                )
                if (status == WorkflowStepStatus.COMPLETED) {
                    MinimalChip(
                        label = "Retry This Step",
                        icon = LucideIcons.RefreshCw,
                        onClick = { if (retryEnabled) onRetry() }
                    )
                }
            }
            ArtifactChipsForText(content = output)
        } else if (status == WorkflowStepStatus.QUEUED && run == null) {
            Text(
                text = step.promptTemplate,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun workflowStatusColor(status: WorkflowStepStatus): Color = when (status) {
    WorkflowStepStatus.QUEUED -> MaterialTheme.colorScheme.onSurfaceVariant
    WorkflowStepStatus.RUNNING -> MaterialTheme.colorScheme.primary
    WorkflowStepStatus.COMPLETED -> LocalAerodockExtraColors.current.statusOnText
    WorkflowStepStatus.ERROR -> MaterialTheme.colorScheme.error
}

private fun formatLatency(latencyMs: Long): String = when {
    latencyMs <= 0L -> "0 ms"
    latencyMs < 1000L -> "$latencyMs ms"
    else -> String.format(java.util.Locale.US, "%.1f s", latencyMs / 1000.0)
}

@Composable
private fun workflowTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
    focusedContainerColor = MaterialTheme.colorScheme.surface,
    unfocusedContainerColor = MaterialTheme.colorScheme.surface
)

/**
 * Custom workflow builder: name/description/category plus add, edit and
 * remove steps. Each step has a role, a prompt template (`{{input}}` and
 * `{{upstream}}` placeholders), and dependency chips for the other steps.
 * Saving validates the graph first; deleting is offered for saved customs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkflowBuilderSheet(
    initial: WorkflowDefinition,
    isExistingCustom: Boolean,
    onDismiss: () -> Unit,
    onSave: (WorkflowDefinition) -> Unit,
    onDelete: (String) -> Unit
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var description by remember(initial.id) { mutableStateOf(initial.description) }
    var category by remember(initial.id) { mutableStateOf(initial.category) }
    var steps by remember(initial.id) { mutableStateOf(initial.steps) }
    var errorMessage by remember(initial.id) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(initial.id) { mutableStateOf(false) }

    fun updateStep(stepId: String, transform: (WorkflowStepDefinition) -> WorkflowStepDefinition) {
        steps = steps.map { if (it.id == stepId) transform(it) else it }
    }

    MinimalSheet(
        onDismiss = onDismiss,
        title = if (isExistingCustom) "Edit workflow" else "New workflow",
        subtitle = "Saved on this device only. {{input}} is your input, {{upstream}} is earlier steps' output.",
        modifier = Modifier.testTag("workflow_builder_sheet")
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Name") },
            singleLine = true,
            colors = workflowTextFieldColors(),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("workflow_builder_name")
        )
        OutlinedTextField(
            value = description,
            onValueChange = { description = it },
            label = { Text("Description") },
            colors = workflowTextFieldColors(),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = category,
            onValueChange = { category = it },
            label = { Text("Category") },
            singleLine = true,
            colors = workflowTextFieldColors(),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Text(
            text = "Steps (${steps.size})",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )

        steps.forEachIndexed { index, step ->
            MinimalCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("workflow_builder_step_${step.id}")
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Step ${index + 1} · ${step.id}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        MinimalChip(
                            label = "Remove step",
                            icon = LucideIcons.Trash,
                            onClick = {
                                steps = steps
                                    .filter { it.id != step.id }
                                    .map { other ->
                                        other.copy(
                                            dependsOn = other.dependsOn.filter { it != step.id },
                                            parentStepId = other.parentStepId
                                                ?.takeIf { it != step.id }
                                        )
                                    }
                            },
                            modifier = Modifier.testTag("workflow_builder_remove_${step.id}")
                        )
                    }
                    OutlinedTextField(
                        value = step.role,
                        onValueChange = { value -> updateStep(step.id) { it.copy(role = value) } },
                        label = { Text("Role (e.g. Researcher)") },
                        singleLine = true,
                        colors = workflowTextFieldColors(),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = step.promptTemplate,
                        onValueChange = { value ->
                            updateStep(step.id) { it.copy(promptTemplate = value) }
                        },
                        label = { Text("Prompt template") },
                        placeholder = { Text("Do this with {{input}}…") },
                        colors = workflowTextFieldColors(),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 80.dp, max = 200.dp)
                    )
                    val otherSteps = steps.filter { it.id != step.id }
                    if (otherSteps.isNotEmpty()) {
                        Text(
                            text = "Runs after (depends on)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            otherSteps.forEach { other ->
                                val isDependency = other.id in step.effectiveDependsOn
                                MinimalChip(
                                    label = other.role.ifBlank { other.id },
                                    selected = isDependency,
                                    onClick = {
                                        updateStep(step.id) { current ->
                                            if (isDependency) {
                                                current.copy(
                                                    dependsOn = current.dependsOn.filter { it != other.id },
                                                    parentStepId = current.parentStepId
                                                        ?.takeIf { it != other.id }
                                                )
                                            } else {
                                                current.copy(
                                                    dependsOn = (current.dependsOn + other.id).distinct(),
                                                    parentStepId = current.parentStepId ?: other.id
                                                )
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        MinimalButton(
            text = "Add step",
            icon = LucideIcons.Plus,
            filled = false,
            onClick = {
                val nextNumber = (steps.mapNotNull {
                    it.id.removePrefix("step_").toIntOrNull()
                }.maxOrNull() ?: steps.size) + 1
                val newId = "step_$nextNumber"
                val parent = steps.lastOrNull()
                steps = steps + WorkflowStepDefinition(
                    id = newId,
                    role = "",
                    promptTemplate = "Use the upstream output:\n\n{{upstream}}",
                    parentStepId = parent?.id,
                    dependsOn = listOfNotNull(parent?.id)
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("workflow_builder_add_step")
        )

        errorMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("workflow_builder_error")
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MinimalButton(
                text = "Cancel",
                filled = false,
                onClick = onDismiss,
                modifier = Modifier.weight(1f)
            )
            MinimalButton(
                text = "Save workflow",
                icon = LucideIcons.Check,
                filled = true,
                onClick = {
                    val candidate = initial.copy(
                        name = name.trim(),
                        description = description.trim(),
                        category = category.trim().ifBlank { "Custom" },
                        steps = steps,
                        isBuiltIn = false
                    )
                    val problems = WorkflowGraph.validate(candidate)
                    if (problems.isNotEmpty()) {
                        errorMessage = problems.joinToString("\n")
                    } else {
                        errorMessage = null
                        onSave(candidate)
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("workflow_builder_save")
            )
        }

        if (isExistingCustom) {
            if (confirmDelete) {
                Text(
                    text = "Delete \"${initial.name}\" for good?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MinimalButton(
                        text = "Keep it",
                        filled = false,
                        onClick = { confirmDelete = false },
                        modifier = Modifier.weight(1f)
                    )
                    MinimalButton(
                        text = "Delete workflow",
                        icon = LucideIcons.Trash,
                        filled = true,
                        onClick = { onDelete(initial.id) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("workflow_builder_delete_confirm")
                    )
                }
            } else {
                MinimalButton(
                    text = "Delete workflow",
                    icon = LucideIcons.Trash,
                    filled = false,
                    onClick = { confirmDelete = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workflow_builder_delete")
                )
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
    }
}
