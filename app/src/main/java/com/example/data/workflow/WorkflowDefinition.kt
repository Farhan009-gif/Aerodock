package com.example.data.workflow

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One sub-agent step in a [WorkflowDefinition].
 *
 * [promptTemplate] may contain `{{input}}` (the workflow input typed by the
 * user) and `{{upstream}}` (the joined outputs of the steps this step depends
 * on). When a step has dependencies but its template never mentions
 * `{{upstream}}`, the upstream outputs are appended to the rendered prompt so
 * downstream steps always see what upstream steps produced.
 *
 * [parentStepId] names the step this one was branched from in the builder; a
 * parent is always also a dependency for scheduling. [dependsOn] lists every
 * step that must finish before this one starts.
 */
data class WorkflowStepDefinition(
    val id: String,
    val role: String,
    val promptTemplate: String,
    val parentStepId: String? = null,
    val dependsOn: List<String> = emptyList()
) {
    /** Every step that must complete first: explicit deps plus the parent. */
    val effectiveDependsOn: List<String>
        get() = (dependsOn + listOfNotNull(parentStepId)).distinct().filter { it != id }
}

/**
 * A named, reusable multi-step sub-agent workflow. Built-in templates ship
 * with the app; custom ones are persisted locally as JSON (see
 * [WorkflowDefinitionStore]). Nothing here leaves the device by itself —
 * running a workflow sends each step prompt to the selected provider.
 */
data class WorkflowDefinition(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val steps: List<WorkflowStepDefinition>,
    val isBuiltIn: Boolean = false
) {
    fun stepById(stepId: String): WorkflowStepDefinition? = steps.firstOrNull { it.id == stepId }

    /** A copy the user can edit and save as their own custom workflow. */
    fun copyAsCustom(): WorkflowDefinition = copy(
        id = "workflow_${UUID.randomUUID().toString().take(12)}",
        name = "$name (copy)",
        isBuiltIn = false
    )
}

/**
 * Graph maths for workflow definitions: validation, topological layers for
 * the visual graph / parallel execution, and prompt rendering. Pure logic,
 * no Android or provider dependency, so it is unit-testable as-is.
 */
object WorkflowGraph {

    const val INPUT_PLACEHOLDER = "{{input}}"
    const val UPSTREAM_PLACEHOLDER = "{{upstream}}"

    /** Human-readable problems with [definition]; empty means runnable. */
    fun validate(definition: WorkflowDefinition): List<String> {
        val errors = mutableListOf<String>()
        if (definition.name.isBlank()) errors += "Workflow name is empty."
        if (definition.steps.isEmpty()) errors += "Add at least one step."

        val ids = definition.steps.map { it.id }
        if (ids.any { it.isBlank() }) errors += "Every step needs an id."
        val duplicateIds = ids.groupBy { it }.filterValues { it.size > 1 }.keys
        if (duplicateIds.isNotEmpty()) {
            errors += "Step ids must be unique (duplicated: ${duplicateIds.joinToString()})."
        }

        val knownIds = ids.toSet()
        for (step in definition.steps) {
            if (step.role.isBlank()) errors += "Step '${step.id}' has no role."
            if (step.promptTemplate.isBlank()) {
                errors += "Step '${step.role.ifBlank { step.id }}' has an empty prompt."
            }
            if (step.parentStepId != null && step.parentStepId !in knownIds) {
                errors += "Step '${step.role}' points at a missing parent step."
            }
            val missingDeps = step.dependsOn.filter { it !in knownIds }
            if (missingDeps.isNotEmpty()) {
                errors += "Step '${step.role}' depends on missing step(s): ${missingDeps.joinToString()}."
            }
            if (step.id in step.dependsOn || step.parentStepId == step.id) {
                errors += "Step '${step.role}' cannot depend on itself."
            }
        }

        if (errors.isEmpty() && layers(definition) == null) {
            errors += "Steps form a dependency cycle — remove one of the links."
        }
        return errors
    }

    /**
     * Steps grouped into execution layers: every step in a layer only depends
     * on earlier layers, so a layer can run in parallel. Returns null when
     * the graph has a cycle (or a dependency that can never be satisfied).
     * Order inside a layer follows the definition order.
     */
    fun layers(definition: WorkflowDefinition): List<List<WorkflowStepDefinition>>? {
        val remaining = definition.steps.toMutableList()
        val placedIds = mutableSetOf<String>()
        val result = mutableListOf<List<WorkflowStepDefinition>>()
        while (remaining.isNotEmpty()) {
            val layer = remaining.filter { step ->
                step.effectiveDependsOn.all { it in placedIds }
            }
            if (layer.isEmpty()) return null
            result += layer
            placedIds += layer.map { it.id }
            remaining.removeAll(layer)
        }
        return result
    }

    /** 0-based layer index per step id, for the layered graph UI. */
    fun layerIndexByStepId(definition: WorkflowDefinition): Map<String, Int> {
        val layers = layers(definition) ?: return definition.steps.associate { it.id to 0 }
        return layers.flatMapIndexed { index, layer -> layer.map { it.id to index } }.toMap()
    }

    /**
     * Renders [step]'s prompt: `{{input}}` becomes the workflow [input],
     * `{{upstream}}` becomes the labelled outputs of its dependencies taken
     * from [upstreamOutputs] (step id to output text). Dependencies whose
     * output is missing are skipped; when the template has no
     * `{{upstream}}` placeholder the upstream block is appended instead.
     */
    fun renderPrompt(
        definition: WorkflowDefinition,
        step: WorkflowStepDefinition,
        input: String,
        upstreamOutputs: Map<String, String>
    ): String {
        val upstreamBlock = step.effectiveDependsOn
            .mapNotNull { depId ->
                val output = upstreamOutputs[depId]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val role = definition.stepById(depId)?.role ?: depId
                "[$role]\n$output"
            }
            .joinToString("\n\n")

        var rendered = step.promptTemplate
            .replace(INPUT_PLACEHOLDER, input)
            .replace(UPSTREAM_PLACEHOLDER, upstreamBlock)
        if (upstreamBlock.isNotBlank() && !step.promptTemplate.contains(UPSTREAM_PLACEHOLDER)) {
            rendered = rendered.trimEnd() + "\n\nUpstream outputs:\n" + upstreamBlock
        }
        return rendered.trim()
    }
}

/** JSON (de)serialisation for [WorkflowDefinition]; the on-disk format. */
object WorkflowDefinitionJson {

    fun encode(definition: WorkflowDefinition): JSONObject = JSONObject().apply {
        put("id", definition.id)
        put("name", definition.name)
        put("description", definition.description)
        put("category", definition.category)
        put("isBuiltIn", definition.isBuiltIn)
        put(
            "steps",
            JSONArray().apply {
                definition.steps.forEach { step ->
                    put(
                        JSONObject().apply {
                            put("id", step.id)
                            put("role", step.role)
                            put("promptTemplate", step.promptTemplate)
                            put("parentStepId", step.parentStepId ?: JSONObject.NULL)
                            put("dependsOn", JSONArray(step.dependsOn))
                        }
                    )
                }
            }
        )
    }

    fun decode(json: JSONObject): WorkflowDefinition? {
        val id = json.optString("id").trim()
        val name = json.optString("name").trim()
        if (id.isEmpty() || name.isEmpty()) return null
        val stepsJson = json.optJSONArray("steps") ?: JSONArray()
        val steps = buildList {
            for (i in 0 until stepsJson.length()) {
                val stepJson = stepsJson.optJSONObject(i) ?: continue
                val stepId = stepJson.optString("id").trim()
                if (stepId.isEmpty()) continue
                val depsJson = stepJson.optJSONArray("dependsOn") ?: JSONArray()
                add(
                    WorkflowStepDefinition(
                        id = stepId,
                        role = stepJson.optString("role"),
                        promptTemplate = stepJson.optString("promptTemplate"),
                        parentStepId = stepJson.optString("parentStepId")
                            .takeIf { it.isNotBlank() && it != "null" },
                        dependsOn = buildList {
                            for (j in 0 until depsJson.length()) {
                                depsJson.optString(j).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                            }
                        }
                    )
                )
            }
        }
        return WorkflowDefinition(
            id = id,
            name = name,
            description = json.optString("description"),
            category = json.optString("category").ifBlank { "Custom" },
            steps = steps,
            isBuiltIn = json.optBoolean("isBuiltIn", false)
        )
    }

    fun encodeList(definitions: List<WorkflowDefinition>): String =
        JSONArray().apply { definitions.forEach { put(encode(it)) } }.toString()

    /** Tolerant decode: unreadable entries are skipped, never thrown. */
    fun decodeList(raw: String): List<WorkflowDefinition> {
        if (raw.isBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { decode(it) }?.let { add(it) }
            }
        }
    }
}

/** Templates that ship with the app. Copy one to customise it. */
object BuiltInWorkflows {

    val all: List<WorkflowDefinition> = listOf(
        WorkflowDefinition(
            id = "builtin_research_factcheck_summarize",
            name = "Research → Fact-Check → Summarize",
            description = "One sub-agent researches the topic, a second checks every claim, a third writes the short summary.",
            category = "Research",
            isBuiltIn = true,
            steps = listOf(
                WorkflowStepDefinition(
                    id = "research",
                    role = "Researcher",
                    promptTemplate = "Research this topic and list the key facts with sources where you can:\n\n{{input}}"
                ),
                WorkflowStepDefinition(
                    id = "fact_check",
                    role = "Fact-Checker",
                    promptTemplate = "Check each claim below. Mark it Supported, Unsupported or Wrong, and say why in one line. " +
                        "Do not add new claims of your own.\n\nTopic: {{input}}\n\nClaims to check:\n{{upstream}}",
                    parentStepId = "research",
                    dependsOn = listOf("research")
                ),
                WorkflowStepDefinition(
                    id = "summarize",
                    role = "Summarizer",
                    promptTemplate = "Write a short, plain summary of the topic using only the claims that survived the fact-check. " +
                        "Mention anything important that was marked Wrong.\n\nTopic: {{input}}\n\nFact-check result:\n{{upstream}}",
                    parentStepId = "fact_check",
                    dependsOn = listOf("fact_check")
                )
            )
        ),
        WorkflowDefinition(
            id = "builtin_spec_to_artifact",
            name = "Spec → HTML / CSV Artifact",
            description = "Turns a spec into a plan, then a single-file HTML page and a CSV table you can open as artifacts.",
            category = "Build",
            isBuiltIn = true,
            steps = listOf(
                WorkflowStepDefinition(
                    id = "plan",
                    role = "Planner",
                    promptTemplate = "Read this spec and write a short build plan: sections, data fields, and what the final page and table must contain.\n\n{{input}}"
                ),
                WorkflowStepDefinition(
                    id = "html_artifact",
                    role = "HTML Builder",
                    promptTemplate = "Build the page from the plan below. Reply with exactly one fenced html code block containing a complete, " +
                        "self-contained HTML file (inline CSS, no external assets, no JavaScript unless the spec truly needs it) and nothing else.\n\n" +
                        "Spec: {{input}}\n\nPlan:\n{{upstream}}",
                    parentStepId = "plan",
                    dependsOn = listOf("plan")
                ),
                WorkflowStepDefinition(
                    id = "csv_artifact",
                    role = "CSV Builder",
                    promptTemplate = "Build the data table from the plan below. Reply with exactly one fenced csv code block (header row first, " +
                        "quote fields that contain commas) and nothing else.\n\nSpec: {{input}}\n\nPlan:\n{{upstream}}",
                    parentStepId = "plan",
                    dependsOn = listOf("plan")
                )
            )
        )
    )
}
