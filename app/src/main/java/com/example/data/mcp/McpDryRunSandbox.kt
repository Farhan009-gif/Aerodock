package com.example.data.mcp

import com.example.data.json.StrictJson
import com.example.data.local.McpServerEntity
import com.example.data.local.McpToolEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * What a dry-run invoke does under the tool's approval policy. The sandbox
 * NEVER calls the real tool: every outcome is simulated and every log entry
 * carries `dryRunSimulated = true`, so a preview can never be mistaken for a
 * real execution.
 */
enum class McpDryRunOutcome(val label: String) {
    /** Policy is NEVER (or the connector/tool is off): invoke is blocked. */
    BLOCKED("Blocked"),
    /** Policy is ASK and the user approved the exact JSON: preview ran. */
    APPROVED_PREVIEW("Approved preview"),
    /** Policy is ASK and the user rejected: nothing ran, not even a preview. */
    REJECTED("Rejected"),
    /** Policy is ALWAYS: preview ran without asking. */
    PREVIEW_RUN("Preview run"),
    /** Arguments were not valid JSON / did not match the schema. */
    INVALID_JSON("Invalid JSON")
}

/** One persistent dry-run log line. [dryRunSimulated] is always true. */
data class McpDryRunLogEntry(
    val id: String,
    val timestampMs: Long,
    val serverId: String,
    val serverName: String,
    val toolName: String,
    val choice: ToolApprovalChoice,
    val outcome: McpDryRunOutcome,
    val argumentsJson: String,
    val message: String,
    val dryRunSimulated: Boolean = true
)

/** Result of validating raw argument JSON, optionally against a tool schema. */
data class McpArgumentsValidation(
    val isValid: Boolean,
    val errorMessage: String? = null,
    /** Pretty-printed arguments when valid, for display and logging. */
    val prettyJson: String? = null
)

/**
 * Pure decision + validation logic for the MCP dry-run sandbox. Policy comes
 * from [ConnectorApprovalPolicy] so the sandbox honours exactly the same
 * ALWAYS / ASK / NEVER rules as the chat loop.
 */
object McpDryRunSandbox {

    /** The gate an invoke would hit, for a resolved [choice]. */
    fun gateForChoice(choice: ToolApprovalChoice): ToolExecutionGate = when (choice) {
        ToolApprovalChoice.ALWAYS -> ToolExecutionGate.AUTO_RUN
        ToolApprovalChoice.ASK -> ToolExecutionGate.ASK_USER
        ToolApprovalChoice.NEVER -> ToolExecutionGate.BLOCK
    }

    /**
     * Full gate for a real tool: a disabled connector or tool blocks even
     * when the stored choice says ALWAYS.
     */
    fun gateForTool(
        tool: McpToolEntity,
        server: McpServerEntity,
        connectorDefaultPolicies: Map<String, ToolApprovalChoice> = emptyMap(),
        perToolPolicies: Map<String, ToolApprovalChoice> = emptyMap(),
        confirmedWriteAlwaysToolIds: Set<String> = emptySet()
    ): ToolExecutionGate = ConnectorApprovalPolicy.evaluateToolExecutionGate(
        tool = tool,
        server = server,
        connectorDefaultPolicies = connectorDefaultPolicies,
        perToolPolicies = perToolPolicies,
        confirmedWriteAlwaysToolIds = confirmedWriteAlwaysToolIds
    )

    fun choiceForGate(gate: ToolExecutionGate): ToolApprovalChoice = when (gate) {
        ToolExecutionGate.AUTO_RUN -> ToolApprovalChoice.ALWAYS
        ToolExecutionGate.ASK_USER -> ToolApprovalChoice.ASK
        ToolExecutionGate.BLOCK -> ToolApprovalChoice.NEVER
    }

    /**
     * Live validation for the inspector: the text must be a JSON object, and
     * when [inputSchemaJson] declares `required` fields or typed `properties`
     * those are checked too. Unknown extra fields are allowed unless the
     * schema sets `additionalProperties: false`.
     */
    fun validateArguments(rawJson: String, inputSchemaJson: String = ""): McpArgumentsValidation {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return McpArgumentsValidation(false, "Arguments are empty — type a JSON object, e.g. {}.")
        }
        // org.json alone would call "{owner: farhan}" valid (unquoted keys
        // and values); check the strict grammar first.
        if (!StrictJson.isValid(trimmed)) {
            return McpArgumentsValidation(
                false,
                "Not valid JSON: check brackets, quotes and commas."
            )
        }
        val parsed = runCatching { JSONObject(trimmed) }.getOrElse {
            return McpArgumentsValidation(
                false,
                "Not valid JSON: ${it.message ?: "arguments must be a JSON object."}"
            )
        }

        val schema = runCatching { JSONObject(inputSchemaJson) }.getOrNull()
        if (schema != null) {
            val required = schema.optJSONArray("required")
            if (required != null) {
                for (i in 0 until required.length()) {
                    val field = required.optString(i)
                    if (field.isNotBlank() && (!parsed.has(field) || parsed.isNull(field))) {
                        return McpArgumentsValidation(false, "Missing required field \"$field\".")
                    }
                }
            }
            val properties = schema.optJSONObject("properties")
            if (properties != null) {
                val keys = parsed.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val propertySchema = properties.optJSONObject(key)
                    if (propertySchema == null) {
                        if (schema.optBoolean("additionalProperties", true) == false) {
                            return McpArgumentsValidation(
                                false,
                                "Field \"$key\" is not in this tool's schema."
                            )
                        }
                        continue
                    }
                    val expectedType = propertySchema.optString("type")
                    if (expectedType.isNotBlank() && !matchesType(parsed.opt(key), expectedType)) {
                        return McpArgumentsValidation(
                            false,
                            "Field \"$key\" should be $expectedType but is ${jsonTypeName(parsed.opt(key))}."
                        )
                    }
                }
            }
        }
        return McpArgumentsValidation(
            isValid = true,
            prettyJson = runCatching { parsed.toString(2) }.getOrDefault(trimmed)
        )
    }

    private fun matchesType(value: Any?, expectedType: String): Boolean = when (expectedType) {
        "string" -> value is String
        "number" -> value is Number
        "integer" -> value is Int || value is Long ||
            (value is Number && value.toDouble() % 1.0 == 0.0)
        "boolean" -> value is Boolean
        "object" -> value is JSONObject
        "array" -> value is JSONArray
        "null" -> value == null || value == JSONObject.NULL
        else -> true // unknown schema type: do not block the preview on it
    }

    private fun jsonTypeName(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> "string"
        is Boolean -> "boolean"
        is JSONObject -> "object"
        is JSONArray -> "array"
        is Number -> "number"
        else -> value.javaClass.simpleName.lowercase()
    }

    /**
     * A starter arguments object built from the tool's schema properties, so
     * the inspector opens with editable, roughly-shaped JSON instead of {}.
     */
    fun skeletonArgumentsJson(inputSchemaJson: String): String {
        val schema = runCatching { JSONObject(inputSchemaJson) }.getOrNull() ?: return "{}"
        val properties = schema.optJSONObject("properties") ?: return "{}"
        val skeleton = JSONObject()
        val keys = properties.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            // Every declared property is included so the user can see what
            // the tool accepts and delete what they don't need.
            val type = properties.optJSONObject(key)?.optString("type").orEmpty()
            skeleton.put(
                key,
                when (type) {
                    "number", "integer" -> 0
                    "boolean" -> false
                    "array" -> JSONArray()
                    "object" -> JSONObject()
                    else -> ""
                }
            )
        }
        return runCatching { skeleton.toString(2) }.getOrDefault("{}")
    }

    /**
     * The simulated preview payload shown after an approved/always invoke.
     * Clearly labelled so nobody reads it as a real tool result.
     */
    fun buildPreviewResultJson(
        serverName: String,
        toolName: String,
        argumentsJson: String
    ): String {
        val arguments = runCatching { JSONObject(argumentsJson) }.getOrDefault(JSONObject())
        return JSONObject().apply {
            put("dryRunSimulated", true)
            put("tool", toolName)
            put("connector", serverName)
            put("arguments", arguments)
            put(
                "note",
                "Dry-run preview only — the tool was NOT called and no data was read or changed."
            )
        }.toString(2)
    }

    fun newLogEntry(
        server: McpServerEntity,
        tool: McpToolEntity,
        choice: ToolApprovalChoice,
        outcome: McpDryRunOutcome,
        argumentsJson: String,
        message: String,
        timestampMs: Long = System.currentTimeMillis()
    ): McpDryRunLogEntry = McpDryRunLogEntry(
        id = "dryrun_${UUID.randomUUID().toString().take(12)}",
        timestampMs = timestampMs,
        serverId = server.id,
        serverName = server.name,
        toolName = tool.toolName,
        choice = choice,
        outcome = outcome,
        argumentsJson = argumentsJson,
        message = message,
        dryRunSimulated = true
    )
}

/** JSON (de)serialisation for [McpDryRunLogEntry]. */
object McpDryRunLogJson {

    fun encode(entry: McpDryRunLogEntry): JSONObject = JSONObject().apply {
        put("id", entry.id)
        put("timestampMs", entry.timestampMs)
        put("serverId", entry.serverId)
        put("serverName", entry.serverName)
        put("toolName", entry.toolName)
        put("choice", entry.choice.name)
        put("outcome", entry.outcome.name)
        put("argumentsJson", entry.argumentsJson)
        put("message", entry.message)
        put("dryRunSimulated", entry.dryRunSimulated)
    }

    fun decode(json: JSONObject): McpDryRunLogEntry? {
        val id = json.optString("id").trim()
        if (id.isEmpty()) return null
        return McpDryRunLogEntry(
            id = id,
            timestampMs = json.optLong("timestampMs"),
            serverId = json.optString("serverId"),
            serverName = json.optString("serverName"),
            toolName = json.optString("toolName"),
            choice = ToolApprovalChoice.fromStored(json.optString("choice")),
            outcome = McpDryRunOutcome.entries
                .firstOrNull { it.name == json.optString("outcome") }
                ?: McpDryRunOutcome.INVALID_JSON,
            argumentsJson = json.optString("argumentsJson"),
            message = json.optString("message"),
            // A stored entry claiming dryRunSimulated=false is never trusted:
            // this log only ever contains simulated previews.
            dryRunSimulated = true
        )
    }

    fun encodeList(entries: List<McpDryRunLogEntry>): String =
        JSONArray().apply { entries.forEach { put(encode(it)) } }.toString()

    fun decodeList(raw: String): List<McpDryRunLogEntry> {
        if (raw.isBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { decode(it) }?.let { add(it) }
            }
        }
    }
}

/**
 * Persistent, local-only dry-run log (one JSON file in the app's private
 * files directory, newest first, capped). Plain file IO — call off the main
 * thread.
 */
class McpDryRunLogStore(private val file: File) {

    fun load(): List<McpDryRunLogEntry> {
        if (!file.exists()) return emptyList()
        val raw = runCatching { file.readText() }.getOrDefault("")
        return McpDryRunLogJson.decodeList(raw)
            .sortedByDescending { it.timestampMs }
            .take(MAX_ENTRIES)
    }

    /** Appends [entry] and returns the full log, newest first. */
    fun append(entry: McpDryRunLogEntry): List<McpDryRunLogEntry> {
        val updated = (listOf(entry) + load()).take(MAX_ENTRIES)
        save(updated)
        return updated
    }

    fun clear(): List<McpDryRunLogEntry> {
        save(emptyList())
        return emptyList()
    }

    private fun save(entries: List<McpDryRunLogEntry>) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(McpDryRunLogJson.encodeList(entries))
        if (!temp.renameTo(file)) {
            file.writeText(McpDryRunLogJson.encodeList(entries))
            temp.delete()
        }
    }

    companion object {
        const val FILE_NAME = "mcp_dry_run_log.json"
        const val MAX_ENTRIES = 200
    }
}
