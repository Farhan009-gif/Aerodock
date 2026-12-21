package com.example.data.workflow

import android.content.Context
import java.io.File

/**
 * Local-only persistence for custom [WorkflowDefinition]s: one JSON file in
 * the app's private files directory. Built-in templates are never written to
 * disk; [loadAll] merges them in front of the saved custom workflows.
 *
 * All calls do plain file IO — invoke them off the main thread.
 */
class WorkflowDefinitionStore(private val file: File) {

    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    /** Custom workflows only, in saved order. Corrupt files read as empty. */
    fun loadCustom(): List<WorkflowDefinition> {
        if (!file.exists()) return emptyList()
        val raw = runCatching { file.readText() }.getOrDefault("")
        return WorkflowDefinitionJson.decodeList(raw)
            .filter { !it.isBuiltIn }
            .distinctBy { it.id }
    }

    /** Built-in templates first, then the user's custom workflows. */
    fun loadAll(): List<WorkflowDefinition> = BuiltInWorkflows.all + loadCustom()

    /** Inserts or replaces a custom workflow by id. Returns the new list. */
    fun upsert(definition: WorkflowDefinition): List<WorkflowDefinition> {
        require(!definition.isBuiltIn) { "Built-in workflows cannot be saved over." }
        val updated = loadCustom().filter { it.id != definition.id } + definition
        saveCustom(updated)
        return BuiltInWorkflows.all + updated
    }

    /** Removes a custom workflow by id. Returns the new list. */
    fun delete(definitionId: String): List<WorkflowDefinition> {
        val updated = loadCustom().filter { it.id != definitionId }
        saveCustom(updated)
        return BuiltInWorkflows.all + updated
    }

    private fun saveCustom(definitions: List<WorkflowDefinition>) {
        file.parentFile?.mkdirs()
        // Write-then-rename so a crash mid-write cannot truncate the store.
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(WorkflowDefinitionJson.encodeList(definitions))
        if (!temp.renameTo(file)) {
            file.writeText(WorkflowDefinitionJson.encodeList(definitions))
            temp.delete()
        }
    }

    companion object {
        const val FILE_NAME = "workflow_definitions.json"
    }
}
