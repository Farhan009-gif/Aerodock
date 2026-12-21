package com.example.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.memory.AerodockMemory
import com.example.data.memory.MemoryEntry
import com.example.ui.components.LucideIcons
import com.example.ui.components.MinimalButton
import com.example.ui.components.MinimalCard
import com.example.ui.components.MinimalChip
import com.example.ui.components.MinimalToggle

/**
 * More-tab card for Aerodock's on-device memory (see AerodockMemory):
 * categorised entries with add, filter, edit, enable/disable, delete and
 * two-tap clear-all. Disabled entries stay stored but are never sent to a
 * model. Self-contained like KairoAccessCard — it talks to the store
 * directly, so the Settings screen only hosts this one card.
 */
@Composable
fun MemoryCard() {
    val context = LocalContext.current
    var loadError by remember { mutableStateOf<String?>(null) }
    var entries by remember {
        mutableStateOf(
            runCatching { AerodockMemory.loadEntries(context) }
                .onFailure { loadError = it.message ?: "Saved memory could not be read." }
                .getOrDefault(emptyList())
        )
    }
    var draft by remember { mutableStateOf("") }
    var draftCategory by remember { mutableStateOf(AerodockMemory.DEFAULT_CATEGORY) }
    var filterCategory by remember { mutableStateOf<String?>(null) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var editCategory by remember { mutableStateOf(AerodockMemory.DEFAULT_CATEGORY) }
    var clearArmed by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    fun reload(message: String) {
        runCatching { AerodockMemory.loadEntries(context) }
            .onSuccess {
                entries = it
                loadError = null
                note = message
            }
            .onFailure { note = it.message ?: "Saved memory could not be read." }
    }

    val visible = AerodockMemory.filterEntries(entries, filterCategory)
    val enabledCount = entries.count { it.enabled }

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
                            imageVector = LucideIcons.Sparkles,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Memory",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Facts the assistant remembers about you across chats. " +
                            "Stored only on this device; enabled facts are included in chats " +
                            "($enabledCount of ${entries.size} on).",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            loadError?.let { error ->
                Text(
                    text = "Memory could not be read: $error Nothing was changed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("memory_load_error")
                )
            }

            if (entries.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .testTag("memory_category_filter")
                ) {
                    MinimalChip(
                        label = "All",
                        selected = filterCategory == null,
                        onClick = { filterCategory = null },
                        testTag = "memory_filter_all"
                    )
                    AerodockMemory.CATEGORIES.forEach { category ->
                        MinimalChip(
                            label = category,
                            selected = filterCategory == category,
                            onClick = { filterCategory = category },
                            testTag = "memory_filter_${category.lowercase()}"
                        )
                    }
                }
            }

            if (entries.isEmpty() && loadError == null) {
                Text(
                    text = "Nothing saved yet. Add a fact below, save one from a chat bubble, " +
                        "or ask the assistant to remember one in a chat.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (visible.isEmpty()) {
                Text(
                    text = "No ${filterCategory.orEmpty()} facts saved yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                visible.forEach { entry ->
                    MemoryEntryRow(
                        entry = entry,
                        isEditing = editingId == entry.id,
                        editDraft = editDraft,
                        editCategory = editCategory,
                        onEditDraftChange = { editDraft = it },
                        onEditCategoryChange = { editCategory = it },
                        onStartEdit = {
                            editingId = entry.id
                            editDraft = entry.text
                            editCategory = entry.category
                            clearArmed = false
                        },
                        onCancelEdit = { editingId = null },
                        onSaveEdit = {
                            val saved = runCatching {
                                AerodockMemory.updateEntry(
                                    context, entry.id, editDraft, editCategory
                                )
                            }.getOrDefault(false)
                            if (saved) {
                                editingId = null
                                reload("Saved.")
                            } else {
                                note = "That edit is blank, over " +
                                    "${AerodockMemory.MAX_FACT_CHARS} characters, or duplicates another fact."
                            }
                        },
                        onToggleEnabled = { enabled ->
                            runCatching {
                                AerodockMemory.setEntryEnabled(context, entry.id, enabled)
                            }.onSuccess {
                                reload(if (enabled) "Fact on — included in chats." else "Fact off — kept, but not sent.")
                            }.onFailure {
                                note = it.message ?: "Could not update that fact."
                            }
                        },
                        onDelete = {
                            runCatching { AerodockMemory.removeEntry(context, entry.id) }
                                .onSuccess { reload("Deleted.") }
                                .onFailure { note = it.message ?: "Could not delete that fact." }
                        }
                    )
                }
            }

            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("Add a fact") },
                placeholder = { Text("e.g. My exhibition project is a laser security alarm") },
                supportingText = {
                    Text("${draft.trim().length}/${AerodockMemory.MAX_FACT_CHARS} characters")
                },
                singleLine = false,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("memory_add_fact_input")
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .testTag("memory_category_selector")
            ) {
                AerodockMemory.CATEGORIES.forEach { category ->
                    MinimalChip(
                        label = category,
                        selected = draftCategory == category,
                        onClick = { draftCategory = category },
                        testTag = "memory_category_${category.lowercase()}"
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MinimalButton(
                    text = "Add",
                    onClick = {
                        val saved = runCatching {
                            AerodockMemory.addEntry(context, draft, draftCategory)
                        }.getOrNull()
                        if (saved != null) {
                            draft = ""
                            clearArmed = false
                            reload("Saved to $draftCategory.")
                        } else {
                            note = "That fact is blank, over " +
                                "${AerodockMemory.MAX_FACT_CHARS} characters, already saved, or memory is full."
                        }
                    },
                    enabled = draft.isNotBlank() && loadError == null,
                    filled = true,
                    testTag = "memory_add_fact_button"
                )
                if (entries.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            if (!clearArmed) {
                                clearArmed = true
                                note = "Tap \"Clear all\" again to delete every saved fact."
                            } else {
                                AerodockMemory.clearFacts(context)
                                entries = emptyList()
                                editingId = null
                                clearArmed = false
                                note = "All facts cleared."
                            }
                        },
                        modifier = Modifier.testTag("memory_clear_all_button")
                    ) {
                        Text(
                            text = if (clearArmed) "Tap again to clear all" else "Clear all",
                            color = if (clearArmed) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                }
            }

            note?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("memory_note")
                )
            }
        }
    }
}

@Composable
private fun MemoryEntryRow(
    entry: MemoryEntry,
    isEditing: Boolean,
    editDraft: String,
    editCategory: String,
    onEditDraftChange: (String) -> Unit,
    onEditCategoryChange: (String) -> Unit,
    onStartEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSaveEdit: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("memory_entry_${entry.id}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Text(
                    text = entry.category + if (entry.enabled) "" else " · off",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            MinimalToggle(
                checked = entry.enabled,
                onCheckedChange = onToggleEnabled,
                testTag = "memory_toggle_${entry.id}"
            )
            IconButton(
                onClick = onStartEdit,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("memory_edit_${entry.id}")
            ) {
                Icon(
                    imageVector = LucideIcons.Edit2,
                    contentDescription = "Edit this fact",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("memory_delete_${entry.id}")
            ) {
                Icon(
                    imageVector = LucideIcons.Trash2,
                    contentDescription = "Delete this fact",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(15.dp)
                )
            }
        }

        if (isEditing) {
            OutlinedTextField(
                value = editDraft,
                onValueChange = onEditDraftChange,
                label = { Text("Edit fact") },
                supportingText = {
                    Text("${editDraft.trim().length}/${AerodockMemory.MAX_FACT_CHARS} characters")
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("memory_edit_input_${entry.id}")
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
            ) {
                AerodockMemory.CATEGORIES.forEach { category ->
                    MinimalChip(
                        label = category,
                        selected = editCategory == category,
                        onClick = { onEditCategoryChange(category) },
                        testTag = "memory_edit_category_${category.lowercase()}"
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MinimalButton(
                    text = "Save",
                    onClick = onSaveEdit,
                    enabled = editDraft.isNotBlank(),
                    filled = true,
                    testTag = "memory_edit_save_${entry.id}"
                )
                TextButton(onClick = onCancelEdit) {
                    Text("Cancel")
                }
            }
        }
    }
}
