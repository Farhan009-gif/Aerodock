package com.example.data.agent

import com.example.data.local.McpApprovalMode
import com.example.data.local.McpServerEntity
import com.example.data.local.McpToolEntity
import com.example.data.local.McpTransportType
import com.example.data.provider.McpToolDefinition
import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in `app_state`: ONE generic tool for reading/writing Aerodock's own
 * app state, so any model can add things the user asks for (RSS feeds,
 * prompts, skills, providers, ...) instead of bouncing the user to Settings.
 * Dispatch lives in OmniStudioViewModel.handleAppStateToolCall and reuses the
 * existing approval sheet + tool-call audit log.
 *
 * Hard boundaries, enforced here before dispatch:
 * - Allowlisted surfaces only. Secrets (API keys, PATs, OAuth/MCP tokens),
 *   biometric gate and approval-policy surfaces are NOT surfaces and any
 *   payload key that looks like a secret/policy knob is rejected.
 * - Approval tiers: reads run directly; low writes show the approval sheet
 *   (conversation-level write approval is honoured); high writes
 *   (providers/models/mcp_servers, work-mode settings) ask EVERY time.
 *
 * Fallback for models with broken tool calling: the model may print a fenced
 * ```aerodock-action {"action":"add","surface":"rss_feeds","payload":{...}}```
 * block; TextToolCallParser turns it into an ordinary app_state call, so the
 * same approval card + dispatcher apply.
 */
object AppStateTool {

    const val APP_STATE_TOOL_NAME = "app_state"

    val SURFACES = listOf(
        "rss_feeds", "settings", "prompts", "memory", "skills", "folders",
        "presets", "workflows", "providers", "models", "mcp_servers", "knowledge"
    )

    private val ACTIONS = setOf("get", "list", "set", "add", "remove")

    /** Surfaces whose writes always ask, even after conversation approval. */
    private val HIGH_TIER_SURFACES = setOf("providers", "models", "mcp_servers")

    /** Settings keys that change who does work / routing: always ask. */
    private val HIGH_TIER_SETTING_KEYS = setOf("work_mode", "subagent_model")

    private val FORBIDDEN_KEY_PARTS = listOf(
        "api_key", "apikey", "token", "secret", "password", "passwd",
        "authorization", "credential", "biometric", "approval", "policy",
        "confirmed_write", "cleartext", "oauth"
    )

    private fun isForbiddenKey(key: String): Boolean {
        val k = key.lowercase()
        return k == "pat" || k.endsWith("_pat") ||
            FORBIDDEN_KEY_PARTS.any { k.contains(it) }
    }

    private const val TOOL_DESCRIPTION =
        "Read or change Aerodock's OWN app state when the user asks you to add, " +
            "change or remove something in the app. Surfaces: rss_feeds " +
            "(payload {name,url} https only), settings (key+value; keys: " +
            "theme_mode, theme_accent, dynamic_color, enter_to_send, " +
            "read_replies_aloud, live_info_web_search, live_info_news, " +
            "live_info_max_searches, work_mode, subagent_model, " +
            "knowledge_auto_inject), prompts ({title,category,prompt_text," +
            "system_prompt}), memory ({fact,category}), skills ({markdown} or " +
            "{name,description,markdown}; set {id,enabled}), folders " +
            "({name,color_hex}), presets ({name,temperature,max_tokens,top_p}), " +
            "workflows ({name,description,category,steps:[{role,prompt}]}), " +
            "providers ({name,base_url,preset,default_chat_model} — NO api " +
            "keys, user adds keys in Settings), models ({provider_id,model_id," +
            "is_combo}), mcp_servers ({name,url,transport} — NO tokens), " +
            "knowledge ({title,text}). Actions: list/get read; add/set/remove " +
            "write (remove needs id). Writes are shown to the user for approval " +
            "first. If tool calling is unavailable, print exactly one fenced " +
            "block: ```aerodock-action {\"action\":\"add\",\"surface\":" +
            "\"rss_feeds\",\"payload\":{\"name\":\"X\",\"url\":\"https://...\"}}```"

    private const val INPUT_SCHEMA_JSON =
        """{"type":"object","properties":{"action":{"type":"string","enum":["get","list","set","add","remove"]},"surface":{"type":"string","enum":["rss_feeds","settings","prompts","memory","skills","folders","presets","workflows","providers","models","mcp_servers","knowledge"]},"id":{"type":"string","description":"Item id for get/remove/set on an existing item."},"key":{"type":"string","description":"Settings key (settings surface)."},"value":{"type":"string","description":"Settings value (settings surface)."},"payload_json":{"type":"string","description":"JSON object string with the item fields for add/set."}},"required":["action","surface"]}"""

    fun buildServerEntity(): McpServerEntity = McpServerEntity(
        id = AskUserTool.ASK_USER_SERVER_ID,
        name = AskUserTool.ASK_USER_SERVER_NAME,
        url = "builtin://assistant",
        transport = McpTransportType.STREAMABLE_HTTP.name,
        authHeaderName = "",
        approvalMode = McpApprovalMode.ASK_EVERY_TIME.name,
        isEnabled = true,
        lastTestStatus = "Built-in app_state tool"
    )

    fun buildToolEntity(): McpToolEntity = McpToolEntity(
        id = "${AskUserTool.ASK_USER_SERVER_ID}:$APP_STATE_TOOL_NAME",
        serverId = AskUserTool.ASK_USER_SERVER_ID,
        serverName = AskUserTool.ASK_USER_SERVER_NAME,
        toolName = APP_STATE_TOOL_NAME,
        description = TOOL_DESCRIPTION,
        inputSchemaJson = INPUT_SCHEMA_JSON,
        isReadOnlyHint = false,
        isEnabled = true
    )

    fun buildToolDefinition(): McpToolDefinition = McpToolDefinition(
        serverId = AskUserTool.ASK_USER_SERVER_ID,
        serverName = AskUserTool.ASK_USER_SERVER_NAME,
        toolName = APP_STATE_TOOL_NAME,
        description = TOOL_DESCRIPTION,
        inputSchemaJson = INPUT_SCHEMA_JSON,
        isReadOnlyHint = false
    )

    data class Call(
        val action: String,
        val surface: String,
        val id: String,
        val key: String,
        val value: String,
        val payload: JSONObject
    ) {
        val isWrite: Boolean get() = action in setOf("set", "add", "remove")
        val isHighTier: Boolean
            get() = surface in HIGH_TIER_SURFACES ||
                (surface == "settings" && key in HIGH_TIER_SETTING_KEYS)
    }

    /** Parses + validates arguments. Returns (call, "") or (null, error). */
    fun parse(argumentsJson: String): Pair<Call?, String> {
        val obj = runCatching { JSONObject(argumentsJson) }.getOrNull()
            ?: return null to "Error: app_state arguments were not valid JSON."
        val action = obj.optString("action").trim().lowercase()
        val surface = obj.optString("surface").trim().lowercase()
        if (action !in ACTIONS) {
            return null to "Error: app_state action must be one of get/list/set/add/remove."
        }
        if (surface !in SURFACES) {
            return null to "Error: app_state surface '$surface' is not allowed. " +
                "Allowed: ${SURFACES.joinToString(", ")}. Secrets and approval " +
                "settings can never be changed by a model."
        }
        // Payload may arrive as payload_json string, payload object, or flat fields.
        val payload = when {
            obj.has("payload") && obj.opt("payload") is JSONObject ->
                obj.getJSONObject("payload")
            obj.optString("payload_json").isNotBlank() ->
                runCatching { JSONObject(obj.optString("payload_json")) }.getOrNull()
                    ?: return null to "Error: app_state payload_json was not a JSON object."
            else -> JSONObject().apply {
                val reserved = setOf("action", "surface", "id", "key", "value", "payload_json")
                obj.keys().forEach { k -> if (k !in reserved) put(k, obj.opt(k)) }
            }
        }
        findForbiddenKey(payload)?.let { bad ->
            return null to "Error: app_state payload key '$bad' is forbidden — " +
                "secrets and approval-policy settings are UI-only. Add the item " +
                "without it and tell the user to enter any key/token in Settings."
        }
        val key = obj.optString("key").ifBlank { payload.optString("key") }.trim()
        if (key.isNotBlank() && isForbiddenKey(key)) {
            return null to "Error: settings key '$key' is forbidden for models."
        }
        return Call(
            action = action,
            surface = surface,
            id = obj.optString("id").ifBlank { payload.optString("id") }.trim(),
            key = key,
            value = if (obj.has("value")) obj.opt("value")?.toString().orEmpty()
                else payload.opt("value")?.toString().orEmpty(),
            payload = payload
        ) to ""
    }

    private fun findForbiddenKey(value: Any?): String? = when (value) {
        is JSONObject -> {
            var found: String? = null
            val keys = value.keys()
            while (found == null && keys.hasNext()) {
                val k = keys.next()
                found = if (isForbiddenKey(k)) k
                    else findForbiddenKey(value.opt(k))
            }
            found
        }
        is JSONArray -> (0 until value.length()).firstNotNullOfOrNull {
            findForbiddenKey(value.opt(it))
        }
        else -> null
    }

    /** Human-readable one-liner for the approval sheet / status line. */
    fun preview(call: Call): String {
        val p = call.payload
        val label = listOf("name", "title", "fact", "url", "model_id", "key")
            .firstNotNullOfOrNull { p.optString(it).takeIf { s -> s.isNotBlank() } }
            ?: call.key.ifBlank { call.id }
        return buildString {
            append(call.action.replaceFirstChar { it.uppercase() })
            append(" ").append(call.surface.replace('_', ' '))
            if (label.isNotBlank()) append(": ").append(label.take(90))
            if (call.surface == "settings" && call.value.isNotBlank()) {
                append(" = ").append(call.value.take(40))
            }
            if (call.isHighTier && call.isWrite) append(" (always asks)")
        }
    }
}
