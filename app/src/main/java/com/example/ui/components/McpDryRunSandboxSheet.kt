package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.local.McpServerEntity
import com.example.data.local.McpToolEntity
import com.example.data.mcp.McpDryRunLogEntry
import com.example.data.mcp.McpDryRunLogStore
import com.example.data.mcp.McpDryRunOutcome
import com.example.data.mcp.McpDryRunSandbox
import com.example.data.mcp.ToolApprovalChoice
import com.example.data.mcp.ToolExecutionGate
import com.example.ui.theme.LocalAerodockExtraColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dry-run inspector for one MCP tool.
 *
 * The user edits the raw argument JSON with live validation, then taps
 * Test / Invoke. What happens follows the tool's real approval policy:
 * - NEVER: the invoke is blocked and logged as BLOCKED.
 * - ASK: an inline approval card shows the exact JSON; Approve runs the
 *   preview, Reject runs nothing. Both are logged.
 * - ALWAYS: the preview runs immediately and is logged.
 *
 * The tool itself is never called — every preview is simulated, labelled
 * `dryRunSimulated = true`, and written to the persistent local log.
 */
@Composable
fun McpDryRunSandboxSheet(
    server: McpServerEntity,
    tool: McpToolEntity,
    choice: ToolApprovalChoice,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logStore = remember(context) {
        McpDryRunLogStore(File(context.filesDir, McpDryRunLogStore.FILE_NAME))
    }
    val gate = remember(choice, server.isEnabled, tool.isEnabled) {
        if (!server.isEnabled || !tool.isEnabled) {
            ToolExecutionGate.BLOCK
        } else {
            McpDryRunSandbox.gateForChoice(choice)
        }
    }
    val effectiveChoice = McpDryRunSandbox.choiceForGate(gate)

    var argumentsText by remember(tool.id) {
        mutableStateOf(McpDryRunSandbox.skeletonArgumentsJson(tool.inputSchemaJson))
    }
    var showSchema by remember(tool.id) { mutableStateOf(false) }
    var pendingApprovalJson by remember(tool.id) { mutableStateOf<String?>(null) }
    var previewResult by remember(tool.id) { mutableStateOf<String?>(null) }
    var statusMessage by remember(tool.id) { mutableStateOf<String?>(null) }
    var logEntries by remember(tool.id) { mutableStateOf<List<McpDryRunLogEntry>>(emptyList()) }

    val validation = remember(argumentsText, tool.inputSchemaJson) {
        McpDryRunSandbox.validateArguments(argumentsText, tool.inputSchemaJson)
    }

    LaunchedEffect(logStore) {
        logEntries = withContext(Dispatchers.IO) { logStore.load() }
    }

    fun record(outcome: McpDryRunOutcome, argumentsJson: String, message: String) {
        val entry = McpDryRunSandbox.newLogEntry(
            server = server,
            tool = tool,
            choice = effectiveChoice,
            outcome = outcome,
            argumentsJson = argumentsJson,
            message = message
        )
        scope.launch {
            logEntries = withContext(Dispatchers.IO) { logStore.append(entry) }
        }
    }

    fun runPreview(outcome: McpDryRunOutcome, exactJson: String) {
        previewResult = McpDryRunSandbox.buildPreviewResultJson(server.name, tool.toolName, exactJson)
        statusMessage = "Preview ran (simulated). The tool was not called."
        record(
            outcome = outcome,
            argumentsJson = exactJson,
            message = "Dry-run preview simulated for ${tool.toolName}; tool was not called."
        )
    }

    fun onInvoke() {
        pendingApprovalJson = null
        previewResult = null
        if (!validation.isValid) {
            statusMessage = validation.errorMessage ?: "Fix the JSON before invoking."
            record(
                outcome = McpDryRunOutcome.INVALID_JSON,
                argumentsJson = argumentsText,
                message = validation.errorMessage ?: "Invalid argument JSON."
            )
            return
        }
        when (gate) {
            ToolExecutionGate.BLOCK -> {
                statusMessage = if (!server.isEnabled || !tool.isEnabled) {
                    "Blocked — this connector or tool is turned off. Nothing ran."
                } else {
                    "Blocked — policy for ${tool.toolName} is Never. Nothing ran."
                }
                record(
                    outcome = McpDryRunOutcome.BLOCKED,
                    argumentsJson = argumentsText,
                    message = statusMessage ?: "Blocked by policy."
                )
            }
            ToolExecutionGate.ASK_USER -> {
                // Show the exact JSON the user typed; approval applies to
                // this text only, and editing it clears the pending card.
                pendingApprovalJson = argumentsText
                statusMessage = "Policy is Ask — approve the exact JSON below to run the preview."
            }
            ToolExecutionGate.AUTO_RUN -> runPreview(McpDryRunOutcome.PREVIEW_RUN, argumentsText)
        }
    }

    MinimalSheet(
        onDismiss = onDismiss,
        title = "Dry-run: ${tool.toolName}",
        subtitle = "${server.name} · policy ${effectiveChoice.label} · simulated only, tool is never called",
        modifier = modifier.testTag("mcp_dry_run_sandbox_sheet")
    ) {
        // Policy explanation, in plain words
        MinimalCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = LucideIcons.Shield,
                        contentDescription = null,
                        tint = when (gate) {
                            ToolExecutionGate.AUTO_RUN -> LocalAerodockExtraColors.current.statusOnText
                            ToolExecutionGate.ASK_USER -> MaterialTheme.colorScheme.primary
                            ToolExecutionGate.BLOCK -> MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = when (gate) {
                            ToolExecutionGate.AUTO_RUN ->
                                "Always — Test / Invoke runs the preview straight away."
                            ToolExecutionGate.ASK_USER ->
                                "Ask — Test / Invoke shows the exact JSON for your approval first."
                            ToolExecutionGate.BLOCK ->
                                "Never — Test / Invoke is blocked and logged. Nothing runs."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = "Every result here is a simulation (dryRunSimulated = true). " +
                        "No request is sent to ${server.name}.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (tool.description.isNotBlank()) {
                    Text(
                        text = tool.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Schema (collapsible)
        MinimalChip(
            label = if (showSchema) "Hide input schema" else "Show input schema",
            icon = LucideIcons.Code,
            onClick = { showSchema = !showSchema },
            modifier = Modifier.testTag("mcp_dry_run_toggle_schema")
        )
        if (showSchema) {
            DryRunMonoBlock(text = tool.inputSchemaJson.ifBlank { "{}" })
        }

        // Raw JSON inspector with live validation
        Text(
            text = "Arguments (raw JSON)",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        OutlinedTextField(
            value = argumentsText,
            onValueChange = { updated ->
                argumentsText = updated
                if (pendingApprovalJson != null && updated != pendingApprovalJson) {
                    pendingApprovalJson = null
                    statusMessage = "JSON changed — tap Test / Invoke again to approve the new text."
                }
            },
            isError = !validation.isValid,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                errorBorderColor = MaterialTheme.colorScheme.error,
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface
            ),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 140.dp, max = 280.dp)
                .testTag("mcp_dry_run_arguments_input")
        )
        Text(
            text = if (validation.isValid) {
                "Valid JSON object" +
                    if (tool.inputSchemaJson.isNotBlank()) " · matches the tool schema checks" else ""
            } else {
                validation.errorMessage ?: "Invalid JSON."
            },
            style = MaterialTheme.typography.labelSmall,
            color = if (validation.isValid) {
                LocalAerodockExtraColors.current.statusOnText
            } else {
                MaterialTheme.colorScheme.error
            },
            modifier = Modifier.testTag("mcp_dry_run_validation_message")
        )

        MinimalButton(
            text = "Test / Invoke (dry-run)",
            icon = LucideIcons.Play,
            filled = true,
            onClick = { onInvoke() },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("mcp_dry_run_invoke_button")
        )

        statusMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("mcp_dry_run_status_message")
            )
        }

        // ASK: inline approval of the exact JSON
        pendingApprovalJson?.let { exactJson ->
            MinimalCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("mcp_dry_run_approval_card"),
                containerColor = LocalAerodockExtraColors.current.toolTint
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Approve this exact call?",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${server.name} · ${tool.toolName} — approving runs the simulated preview only.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    DryRunMonoBlock(text = exactJson)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MinimalButton(
                            text = "Reject",
                            icon = LucideIcons.X,
                            filled = false,
                            onClick = {
                                pendingApprovalJson = null
                                previewResult = null
                                statusMessage = "Rejected — nothing ran, not even the preview."
                                record(
                                    outcome = McpDryRunOutcome.REJECTED,
                                    argumentsJson = exactJson,
                                    message = "User rejected the dry-run call for ${tool.toolName}."
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mcp_dry_run_reject_button")
                        )
                        MinimalButton(
                            text = "Approve",
                            icon = LucideIcons.Check,
                            filled = true,
                            onClick = {
                                pendingApprovalJson = null
                                runPreview(McpDryRunOutcome.APPROVED_PREVIEW, exactJson)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mcp_dry_run_approve_button")
                        )
                    }
                }
            }
        }

        // Simulated preview result
        previewResult?.let { result ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Preview result — dry-run simulated (dryRunSimulated = true)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                DryRunMonoBlock(text = result)
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outline)

        // Persistent log (this tool first, then everything else)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Dry-run log (${logEntries.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (logEntries.isNotEmpty()) {
                MinimalChip(
                    label = "Clear log",
                    icon = LucideIcons.Trash,
                    onClick = {
                        scope.launch {
                            logEntries = withContext(Dispatchers.IO) { logStore.clear() }
                        }
                    },
                    modifier = Modifier.testTag("mcp_dry_run_clear_log")
                )
            }
        }
        if (logEntries.isEmpty()) {
            Text(
                text = "No dry-runs yet. Invokes, blocks, approvals and rejections are saved here on this device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val sorted = logEntries.sortedWith(
                compareByDescending<McpDryRunLogEntry> {
                    it.serverId == server.id && it.toolName == tool.toolName
                }.thenByDescending { it.timestampMs }
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                sorted.take(50).forEach { entry ->
                    DryRunLogRow(entry = entry)
                }
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
    }
}

@Composable
private fun DryRunMonoBlock(text: String) {
    SelectionContainer {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
                .padding(12.dp)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun DryRunLogRow(entry: McpDryRunLogEntry) {
    val timeText = remember(entry.timestampMs) {
        SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(entry.timestampMs))
    }
    MinimalCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${entry.outcome.label} · ${entry.toolName}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = when (entry.outcome) {
                        McpDryRunOutcome.BLOCKED, McpDryRunOutcome.REJECTED,
                        McpDryRunOutcome.INVALID_JSON -> MaterialTheme.colorScheme.error
                        McpDryRunOutcome.APPROVED_PREVIEW, McpDryRunOutcome.PREVIEW_RUN ->
                            LocalAerodockExtraColors.current.statusOnText
                    }
                )
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = "${entry.serverName} · policy ${entry.choice.label} · dryRunSimulated = ${entry.dryRunSimulated}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = entry.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (entry.argumentsJson.isNotBlank()) {
                Text(
                    text = entry.argumentsJson,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4
                )
            }
        }
    }
}
