package com.example.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.artifact.Artifact
import com.example.data.artifact.ArtifactExtractor
import com.example.data.artifact.ArtifactKind
import com.example.data.artifact.CsvParser
import com.example.data.artifact.JsonPrettyPrinter
import com.example.ui.theme.LocalAerodockExtraColors

/**
 * "Open Artifact" chip for one extracted [artifact]. Shared by chat replies,
 * workflow step outputs, and anywhere else model text can contain fenced
 * html/svg/csv/json/markdown/code blocks.
 */
@Composable
fun OpenArtifactChip(
    artifact: Artifact,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    MinimalChip(
        label = "Open Artifact · ${artifact.title}",
        icon = LucideIcons.Layers,
        onClick = onClick,
        modifier = modifier.testTag("open_artifact_chip_${artifact.id}")
    )
}

/**
 * Drop-in row: extracts artifacts from [content] and renders an
 * [OpenArtifactChip] for each, opening [ArtifactViewerSheet] on tap.
 * Renders nothing when the text has no fenced artifact blocks.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ArtifactChipsForText(
    content: String,
    modifier: Modifier = Modifier,
    onCopiedToast: (String) -> Unit = {}
) {
    val artifacts = remember(content) { ArtifactExtractor.extract(content) }
    if (artifacts.isEmpty()) return
    var openArtifact by remember { mutableStateOf<Artifact?>(null) }
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        artifacts.forEach { artifact ->
            OpenArtifactChip(
                artifact = artifact,
                onClick = { openArtifact = artifact }
            )
        }
    }
    openArtifact?.let { artifact ->
        ArtifactViewerSheet(
            artifact = artifact,
            onDismiss = { openArtifact = null },
            onCopiedToast = onCopiedToast
        )
    }
}

/**
 * Full-screen artifact sheet: Preview / Source tabs, Copy, and Export/Save
 * (system file picker, so the user chooses where the file goes).
 *
 * HTML and SVG preview in the sandboxed [WebViewPreviewer] (no network, no
 * bridges, no file access) with JavaScript OFF unless the user explicitly
 * turns it on for this artifact.
 */
@Composable
fun ArtifactViewerSheet(
    artifact: Artifact,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onCopiedToast: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var selectedTab by remember(artifact.id) { mutableIntStateOf(0) } // 0 Preview, 1 Source
    var allowJavaScript by remember(artifact.id) { mutableStateOf(false) }
    var copied by remember(artifact.id) { mutableStateOf(false) }
    var saveMessage by remember(artifact.id) { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(artifact.mimeType)
    ) { uri ->
        if (uri == null) {
            saveMessage = "Export cancelled — nothing was saved."
        } else {
            val saved = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(artifact.content.toByteArray(Charsets.UTF_8))
                } ?: error("Could not open the chosen file.")
            }
            saveMessage = if (saved.isSuccess) {
                "Saved ${artifact.suggestedFileName}."
            } else {
                "Could not save: ${saved.exceptionOrNull()?.message ?: "unknown error"}"
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = modifier
                .fillMaxSize()
                .testTag("artifact_viewer_sheet")
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header: kind + title, close
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = LucideIcons.Layers,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = artifact.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${artifact.kind.label} · ${artifact.content.length} characters",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    MinimalChip(
                        label = "Close",
                        icon = LucideIcons.X,
                        onClick = onDismiss,
                        modifier = Modifier.testTag("artifact_viewer_close")
                    )
                }

                MinimalSegmentedControl(
                    options = listOf("Preview", "Source"),
                    selectedIndex = selectedTab,
                    onSelect = { selectedTab = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .testTag("artifact_viewer_tabs")
                )
                Spacer(modifier = Modifier.height(12.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp)
                ) {
                    if (selectedTab == 1) {
                        ArtifactSourceView(artifact = artifact)
                    } else {
                        ArtifactPreviewView(
                            artifact = artifact,
                            allowJavaScript = allowJavaScript,
                            onAllowJavaScriptChange = { allowJavaScript = it }
                        )
                    }
                }

                saveMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MinimalButton(
                        text = if (copied) "Copied" else "Copy",
                        icon = LucideIcons.Copy,
                        filled = false,
                        onClick = {
                            clipboard.setText(AnnotatedString(artifact.content))
                            copied = true
                            onCopiedToast("Artifact copied")
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("artifact_viewer_copy")
                    )
                    MinimalButton(
                        text = "Export / Save",
                        icon = LucideIcons.Download,
                        filled = true,
                        onClick = { exportLauncher.launch(artifact.suggestedFileName) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("artifact_viewer_export")
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtifactPreviewView(
    artifact: Artifact,
    allowJavaScript: Boolean,
    onAllowJavaScriptChange: (Boolean) -> Unit
) {
    when (artifact.kind) {
        ArtifactKind.HTML, ArtifactKind.SVG -> {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "JavaScript",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (allowJavaScript) {
                                "On for this artifact — still no network, no bridges."
                            } else {
                                "Off. Turn on only if this page needs scripts to render."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    MinimalToggle(
                        checked = allowJavaScript,
                        onCheckedChange = onAllowJavaScriptChange,
                        testTag = "artifact_allow_javascript_toggle"
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                val html = if (artifact.kind == ArtifactKind.SVG) {
                    "<html><body style=\"margin:0;display:flex;align-items:center;justify-content:center;min-height:100vh\">" +
                        artifact.content + "</body></html>"
                } else {
                    artifact.content
                }
                WebViewPreviewer(
                    html = html,
                    title = "${artifact.kind.label} preview · sandboxed",
                    javaScriptEnabled = allowJavaScript,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }
        }

        ArtifactKind.CSV -> ArtifactCsvTable(content = artifact.content)

        ArtifactKind.JSON -> {
            val pretty = remember(artifact.content) { JsonPrettyPrinter.prettyPrint(artifact.content) }
            Column(modifier = Modifier.fillMaxSize()) {
                if (!pretty.isValid) {
                    Text(
                        text = "This JSON does not parse: ${pretty.errorMessage ?: "invalid JSON"} Showing it as written.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                MonospaceScrollText(text = pretty.text, modifier = Modifier.weight(1f))
            }
        }

        ArtifactKind.MARKDOWN -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
            ) {
                RunwayRichMarkdownRenderer(content = artifact.content)
            }
        }

        ArtifactKind.CODE -> MonospaceScrollText(text = artifact.content, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun ArtifactSourceView(artifact: Artifact) {
    MonospaceScrollText(text = artifact.content, modifier = Modifier.fillMaxSize())
}

@Composable
private fun MonospaceScrollText(text: String, modifier: Modifier = Modifier) {
    val extraColors = LocalAerodockExtraColors.current
    SelectionContainer(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(16.dp))
                .background(extraColors.toolTint)
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(14.dp)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                softWrap = false
            )
        }
    }
}

@Composable
private fun ArtifactCsvTable(content: String) {
    val rows = remember(content) { CsvParser.parse(content) }
    if (rows.isEmpty()) {
        Text(
            text = "This CSV has no rows to show. Check the Source tab.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    val columnCount = rows.maxOf { it.size }
    val maxShownRows = 200
    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            text = "${rows.size} rows · $columnCount columns" +
                if (rows.size > maxShownRows) " · showing first $maxShownRows" else "",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(16.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
        ) {
            Column {
                rows.take(maxShownRows).forEachIndexed { rowIndex, row ->
                    Row(
                        modifier = Modifier.background(
                            if (rowIndex == 0) {
                                MaterialTheme.colorScheme.surfaceVariant
                            } else {
                                MaterialTheme.colorScheme.surface
                            }
                        )
                    ) {
                        for (columnIndex in 0 until columnCount) {
                            Text(
                                text = row.getOrElse(columnIndex) { "" },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontWeight = if (rowIndex == 0) FontWeight.Bold else FontWeight.Normal
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .width(140.dp)
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                    }
                    if (rowIndex < minOf(rows.size, maxShownRows) - 1) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    }
                }
            }
        }
    }
}
