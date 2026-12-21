package com.example.data.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Aerodock's persistent on-device memory: durable facts about the user,
 * their projects and their preferences, saved across chats. This sits
 * ALONGSIDE the cross-chat work brief (v2.7 previousWorkBrief, which
 * distils the last chat's tool work) — the brief says what was done
 * recently; these facts say what is true about the user in general.
 *
 * Storage is SharedPreferences holding a JSON array — the same pattern as
 * KairoRelayPrefs — so there is no Room migration. Each entry carries an
 * id, text, category, enabled flag and updatedAt. The original format was
 * a JSON array of plain strings; those migrate in place on first load
 * (category "General", enabled, deterministic ids) and are rewritten in
 * the new format, so no saved fact is lost.
 *
 * Facts are added by the user in More (Memory card), from a chat bubble
 * ("Save as Memory"), or by the model through the approval-gated
 * `remember_fact` tool. Enabled entries ride in every chat's system
 * prompt (see promptBlock), capped so memory can never crowd out the
 * conversation. Disabled entries stay stored but are never sent.
 */
data class MemoryEntry(
    val id: String,
    val text: String,
    val category: String = AerodockMemory.DEFAULT_CATEGORY,
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis()
)

object AerodockMemory {

    private const val PREFS_NAME = "aerodock_memory"
    private const val KEY_FACTS = "facts_json"

    const val MAX_FACTS: Int = 100
    const val MAX_FACT_CHARS: Int = 300
    const val MAX_PROMPT_CHARS: Int = 2000
    const val DEFAULT_CATEGORY: String = "General"

    /** The fixed category set the Memory card offers. */
    val CATEGORIES: List<String> = listOf(
        "General", "Personal", "Preference", "Project", "School", "Work"
    )

    fun normalizeCategory(category: String?): String =
        CATEGORIES.firstOrNull { it.equals(category?.trim(), ignoreCase = true) }
            ?: DEFAULT_CATEGORY

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Parses stored JSON into entries. Plain-string elements are the legacy
     * format and migrate to enabled "General" entries with deterministic
     * ids (stable across loads even before the rewrite lands). Object
     * elements read id/text/category/enabled/updatedAt with safe defaults.
     * Malformed JSON throws — callers surface it instead of silently
     * treating a corrupt store as empty and overwriting it.
     */
    fun parseStored(raw: String?, now: Long = System.currentTimeMillis()): List<MemoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = JSONArray(raw)
        val entries = mutableListOf<MemoryEntry>()
        for (i in 0 until array.length()) {
            when (val element = array.opt(i)) {
                is String -> {
                    val text = element.trim()
                    if (text.isNotEmpty()) {
                        entries.add(
                            MemoryEntry(
                                id = "migrated-$i-${text.hashCode().toUInt().toString(16)}",
                                text = text,
                                category = DEFAULT_CATEGORY,
                                enabled = true,
                                updatedAt = now
                            )
                        )
                    }
                }
                is JSONObject -> {
                    val text = element.optString("text", "").trim()
                    if (text.isNotEmpty()) {
                        entries.add(
                            MemoryEntry(
                                id = element.optString("id", "").ifBlank {
                                    "migrated-$i-${text.hashCode().toUInt().toString(16)}"
                                },
                                text = text,
                                category = normalizeCategory(element.optString("category", "")),
                                enabled = element.optBoolean("enabled", true),
                                updatedAt = element.optLong("updatedAt", now)
                            )
                        )
                    }
                }
                else -> throw IllegalStateException(
                    "Saved memory entry ${i + 1} is in an unknown format; nothing was changed."
                )
            }
        }
        return entries
    }

    fun serialize(entries: List<MemoryEntry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("text", entry.text)
                    .put("category", normalizeCategory(entry.category))
                    .put("enabled", entry.enabled)
                    .put("updatedAt", entry.updatedAt)
            )
        }
        return array.toString()
    }

    /** Category filter for the Memory card; null/"All" keeps everything. */
    fun filterEntries(entries: List<MemoryEntry>, category: String?): List<MemoryEntry> {
        if (category.isNullOrBlank() || category.equals("All", ignoreCase = true)) return entries
        val wanted = normalizeCategory(category)
        return entries.filter { normalizeCategory(it.category) == wanted }
    }

    /**
     * The system-prompt block for [entries]: enabled entries only, whole
     * lines only, capped at [maxChars]. Null when nothing is enabled.
     */
    fun promptBlockFor(
        entries: List<MemoryEntry>,
        maxChars: Int = MAX_PROMPT_CHARS
    ): String? {
        val enabled = entries.filter { it.enabled && it.text.isNotBlank() }
        if (enabled.isEmpty()) return null
        val header = "What you remember about the user (facts they saved in this app, stored on-device):"
        if (header.length > maxChars) return null
        val block = StringBuilder(header)
        for (entry in enabled) {
            val line = "\n- [${normalizeCategory(entry.category)}] ${entry.text.trim()}"
            if (block.length + line.length > maxChars) continue
            block.append(line)
        }
        // Header alone (every fact too long for the cap) is not a memory.
        return if (block.length == header.length) null else block.toString()
    }

    /**
     * Loads entries, migrating legacy plain strings in place. Throws on a
     * corrupt store so the UI can say so plainly.
     */
    fun loadEntries(context: Context): List<MemoryEntry> {
        val raw = prefs(context).getString(KEY_FACTS, null) ?: return emptyList()
        val entries = parseStored(raw)
        val isLegacy = runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).any { array.opt(it) is String }
        }.getOrDefault(false)
        if (isLegacy) saveEntries(context, entries)
        return entries
    }

    private fun saveEntries(context: Context, entries: List<MemoryEntry>) {
        prefs(context).edit().putString(KEY_FACTS, serialize(entries)).apply()
    }

    /** Back-compat plain texts (all entries, enabled or not). */
    fun loadFacts(context: Context): List<String> =
        loadEntries(context).map { it.text }

    /**
     * Adds an entry. Returns the saved entry, or null when the text was
     * blank, longer than [MAX_FACT_CHARS] after whitespace cleanup (never
     * silently truncated — the caller tells the user), a duplicate of an
     * existing entry, or the store is full.
     */
    fun addEntry(
        context: Context,
        text: String,
        category: String = DEFAULT_CATEGORY,
        now: Long = System.currentTimeMillis()
    ): MemoryEntry? {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty() || clean.length > MAX_FACT_CHARS) return null
        val entries = loadEntries(context)
        if (entries.any { it.text.equals(clean, ignoreCase = true) }) return null
        if (entries.size >= MAX_FACTS) return null
        val entry = MemoryEntry(
            id = UUID.randomUUID().toString(),
            text = clean,
            category = normalizeCategory(category),
            enabled = true,
            updatedAt = now
        )
        saveEntries(context, entries + entry)
        return entry
    }

    /** Back-compat add used by the remember_fact tool. */
    fun addFact(context: Context, fact: String): Boolean =
        addEntry(context, fact) != null

    /**
     * Edits text/category of one entry. False when the id is unknown, the
     * new text is blank/overlong, or it duplicates another entry.
     */
    fun updateEntry(
        context: Context,
        id: String,
        text: String,
        category: String,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty() || clean.length > MAX_FACT_CHARS) return false
        val entries = loadEntries(context)
        if (entries.none { it.id == id }) return false
        if (entries.any { it.id != id && it.text.equals(clean, ignoreCase = true) }) return false
        saveEntries(
            context,
            entries.map { entry ->
                if (entry.id == id) {
                    entry.copy(
                        text = clean,
                        category = normalizeCategory(category),
                        updatedAt = now
                    )
                } else {
                    entry
                }
            }
        )
        return true
    }

    fun setEntryEnabled(
        context: Context,
        id: String,
        enabled: Boolean,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        val entries = loadEntries(context)
        if (entries.none { it.id == id }) return false
        saveEntries(
            context,
            entries.map { entry ->
                if (entry.id == id) entry.copy(enabled = enabled, updatedAt = now) else entry
            }
        )
        return true
    }

    fun removeEntry(context: Context, id: String) {
        saveEntries(context, loadEntries(context).filterNot { it.id == id })
    }

    fun removeFact(context: Context, fact: String) {
        saveEntries(context, loadEntries(context).filterNot { it.text == fact })
    }

    fun clearFacts(context: Context) {
        prefs(context).edit().remove(KEY_FACTS).apply()
    }

    /**
     * The system-prompt block carrying the enabled saved facts, or null
     * when none are enabled. Capped so a long memory can never crowd out
     * the actual conversation.
     */
    fun promptBlock(context: Context): String? =
        promptBlockFor(loadEntries(context))
}
