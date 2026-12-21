package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.knowledge.KnowledgeRag
import com.example.data.knowledge.KnowledgeRepository
import com.example.data.knowledge.KnowledgeSearchResult
import com.example.data.local.KnowledgeChunkEntity
import com.example.data.local.KnowledgeDocumentEntity
import com.example.data.local.OmniDatabase
import com.example.ui.components.LucideIcons
import com.example.ui.components.MinimalButton
import com.example.ui.components.MinimalCard
import com.example.ui.components.MinimalToggle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * More-tab Knowledge (local RAG) card, next to MemoryCard: import txt/md/
 * csv/json/code/PDF or paste text, pause/resume documents, inspect their
 * chunks, delete them, and test live BM25 search with scores and matched
 * terms. Self-contained like MemoryCard — it builds its repository from
 * the app database; everything stays on-device.
 */
@Composable
fun KnowledgeCard() {
    val context = LocalContext.current
    val repository = remember {
        KnowledgeRepository(
            context.applicationContext,
            OmniDatabase.getInstance(context.applicationContext).omniDao()
        )
    }
    val scope = rememberCoroutineScope()
    val documents by repository.documentsFlow.collectAsStateWithLifecycle(
        initialValue = emptyList()
    )
    var autoInject by remember {
        mutableStateOf(KnowledgeRepository.isAutoInjectEnabled(context))
    }
    var note by remember { mutableStateOf<String?>(null) }
    var noteIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var showPaste by remember { mutableStateOf(false) }
    var pasteTitle by remember { mutableStateOf("") }
    var pasteText by remember { mutableStateOf("") }
    var expandedDocId by remember { mutableStateOf<String?>(null) }
    var expandedChunks by remember { mutableStateOf<List<KnowledgeChunkEntity>>(emptyList()) }
    var deleteArmedId by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<KnowledgeSearchResult>>(emptyList()) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searched by remember { mutableStateOf(false) }

    fun showNote(message: String, isError: Boolean = false) {
        note = message
        noteIsError = isError
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val messages = mutableListOf<String>()
            var failures = 0
            for (uri in uris) {
                repository.importFromUri(uri)
                    .onSuccess { result ->
                        messages.add(
                            "Imported \"${result.document.title}\" " +
                                "(${result.document.chunkCount} chunks)." +
                                (result.warning?.let { " $it" } ?: "")
                        )
                    }
                    .onFailure { error ->
                        failures++
                        messages.add(error.message ?: "Import failed.")
                    }
            }
            busy = false
            showNote(messages.joinToString("\n"), isError = failures > 0)
        }
    }

    // Live search tester: same repository search chat auto-injection uses.
    LaunchedEffect(searchQuery, documents) {
        val query = searchQuery.trim()
        if (query.isEmpty()) {
            searchResults = emptyList()
            searchError = null
            searched = false
            return@LaunchedEffect
        }
        delay(300)
        runCatching { repository.search(query, topK = 5) }
            .onSuccess {
                searchResults = it
                searchError = null
                searched = true
            }
            .onFailure {
                searchResults = emptyList()
                searchError = it.message ?: "Search failed."
                searched = true
            }
    }

    val activeCount = documents.count { it.isActive }

    MinimalCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.size(32.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = LucideIcons.Layers,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Knowledge",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Documents the assistant can search on this device (BM25). " +
                            "$activeCount of ${documents.size} active; paused documents are never searched.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-inject in chats",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Add the best-matching chunks to each chat message, within the context budget.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MinimalToggle(
                    checked = autoInject,
                    onCheckedChange = { enabled ->
                        autoInject = enabled
                        KnowledgeRepository.setAutoInjectEnabled(context, enabled)
                        showNote(
                            if (enabled) {
                                "Knowledge auto-inject on."
                            } else {
                                "Knowledge auto-inject off — documents stay stored."
                            }
                        )
                    },
                    testTag = "knowledge_auto_inject_toggle"
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.horizontalScroll(rememberScrollState())
            ) {
                MinimalButton(
                    text = if (busy) "Importing…" else "Upload file",
                    icon = LucideIcons.Download,
                    onClick = {
                        filePicker.launch(
                            arrayOf(
                                "text/*", "application/json", "application/pdf",
                                "application/xml", "application/javascript"
                            )
                        )
                    },
                    enabled = !busy,
                    filled = true,
                    testTag = "knowledge_upload_button"
                )
                MinimalButton(
                    text = "Paste text",
                    icon = LucideIcons.Edit2,
                    onClick = { showPaste = !showPaste },
                    enabled = !busy,
                    filled = false,
                    testTag = "knowledge_paste_button"
                )
            }
            Text(
                text = "Accepts txt, md, csv, json and code files, plus PDFs with selectable text " +
                    "(PDF extraction is best-effort). 10 MB per file.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (showPaste) {
                OutlinedTextField(
                    value = pasteTitle,
                    onValueChange = { pasteTitle = it },
                    label = { Text("Title") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("knowledge_paste_title")
                )
                OutlinedTextField(
                    value = pasteText,
                    onValueChange = { pasteText = it },
                    label = { Text("Text to index") },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 110.dp)
                        .testTag("knowledge_paste_text")
                )
                MinimalButton(
                    text = "Add pasted text",
                    onClick = {
                        scope.launch {
                            busy = true
                            repository.importPaste(pasteTitle, pasteText)
                                .onSuccess { result ->
                                    pasteTitle = ""
                                    pasteText = ""
                                    showPaste = false
                                    showNote(
                                        "Imported \"${result.document.title}\" " +
                                            "(${result.document.chunkCount} chunks)."
                                    )
                                }
                                .onFailure { error ->
                                    showNote(error.message ?: "Paste import failed.", isError = true)
                                }
                            busy = false
                        }
                    },
                    enabled = !busy && pasteText.isNotBlank(),
                    filled = true,
                    testTag = "knowledge_paste_add_button"
                )
            }

            if (documents.isEmpty()) {
                Text(
                    text = "No documents yet. Upload a file or paste text to build your library.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                documents.forEach { document ->
                    KnowledgeDocumentRow(
                        document = document,
                        expanded = expandedDocId == document.id,
                        chunks = if (expandedDocId == document.id) expandedChunks else emptyList(),
                        deleteArmed = deleteArmedId == document.id,
                        onToggleActive = { active ->
                            scope.launch {
                                runCatching { repository.setDocumentActive(document.id, active) }
                                    .onSuccess {
                                        showNote(
                                            if (active) {
                                                "\"${document.title}\" active — searched in chats."
                                            } else {
                                                "\"${document.title}\" paused — skipped by search."
                                            }
                                        )
                                    }
                                    .onFailure {
                                        showNote(it.message ?: "Could not update that document.", isError = true)
                                    }
                            }
                        },
                        onToggleInspector = {
                            if (expandedDocId == document.id) {
                                expandedDocId = null
                                expandedChunks = emptyList()
                            } else {
                                expandedDocId = document.id
                                expandedChunks = emptyList()
                                scope.launch {
                                    runCatching { repository.chunksForDocument(document.id) }
                                        .onSuccess { chunks ->
                                            if (expandedDocId == document.id) {
                                                expandedChunks = chunks
                                            }
                                        }
                                        .onFailure {
                                            showNote(
                                                it.message ?: "Could not load chunks.",
                                                isError = true
                                            )
                                        }
                                }
                            }
                        },
                        onDelete = {
                            if (deleteArmedId != document.id) {
                                deleteArmedId = document.id
                                showNote("Tap delete again to remove \"${document.title}\" and its chunks.")
                            } else {
                                deleteArmedId = null
                                if (expandedDocId == document.id) expandedDocId = null
                                scope.launch {
                                    runCatching { repository.deleteDocument(document.id) }
                                        .onSuccess { showNote("Deleted \"${document.title}\".") }
                                        .onFailure {
                                            showNote(
                                                it.message ?: "Could not delete that document.",
                                                isError = true
                                            )
                                        }
                                }
                            }
                        }
                    )
                }
            }

            // Live search tester.
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("Test search") },
                placeholder = { Text("What would a chat message ask?") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("knowledge_search_input")
            )
            when {
                searchError != null -> Text(
                    text = "Search failed: $searchError",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("knowledge_search_error")
                )
                searched && searchResults.isEmpty() -> Text(
                    text = if (KnowledgeRag.tokenize(searchQuery).isEmpty()) {
                        "That query is only common words, so nothing can match. Try specific terms."
                    } else if (activeCount == 0) {
                        "No active documents to search. Import one or un-pause a document."
                    } else {
                        "No chunks matched. Paused documents are skipped."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("knowledge_search_empty")
                )
                searchResults.isNotEmpty() -> Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.testTag("knowledge_search_results")
                ) {
                    searchResults.forEach { result ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "${result.documentTitle} · chunk ${result.chunkIndex + 1} · " +
                                    "score ${String.format(Locale.US, "%.2f", result.score)}",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Matched: ${result.matchedTerms.joinToString(", ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = result.snippet,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            note?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (noteIsError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.testTag("knowledge_note")
                )
            }
        }
    }
}

@Composable
private fun KnowledgeDocumentRow(
    document: KnowledgeDocumentEntity,
    expanded: Boolean,
    chunks: List<KnowledgeChunkEntity>,
    deleteArmed: Boolean,
    onToggleActive: (Boolean) -> Unit,
    onToggleInspector: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("knowledge_document_${document.id}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = document.title,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                    color = if (document.isActive) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${document.sourceName} · ${document.chunkCount} chunks · " +
                        "${document.charCount} chars" +
                        if (document.isActive) "" else " · paused",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            MinimalToggle(
                checked = document.isActive,
                onCheckedChange = onToggleActive,
                testTag = "knowledge_active_${document.id}"
            )
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("knowledge_delete_${document.id}")
            ) {
                Icon(
                    imageVector = LucideIcons.Trash2,
                    contentDescription = if (deleteArmed) {
                        "Tap again to delete this document"
                    } else {
                        "Delete this document"
                    },
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(15.dp)
                )
            }
        }

        document.extractionWarning?.let { warning ->
            Text(
                text = warning,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        if (deleteArmed) {
            Text(
                text = "Tap the trash icon again to delete this document and its chunks.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        TextButton(
            onClick = onToggleInspector,
            modifier = Modifier.testTag("knowledge_inspect_${document.id}")
        ) {
            Text(if (expanded) "Hide chunks" else "Inspect chunks")
        }

        if (expanded) {
            if (chunks.isEmpty()) {
                Text(
                    text = "Loading chunks…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                        .testTag("knowledge_chunks_${document.id}")
                ) {
                    chunks.forEach { chunk ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Chunk ${chunk.chunkIndex + 1} · ${chunk.charCount} chars",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = chunk.text,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}
