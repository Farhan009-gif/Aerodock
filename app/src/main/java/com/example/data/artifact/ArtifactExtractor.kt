package com.example.data.artifact

import com.example.data.json.StrictJson
import org.json.JSONArray
import org.json.JSONObject

/** Kinds of fenced block the shared artifact viewer knows how to preview. */
enum class ArtifactKind(val label: String, val fileExtension: String, val mimeType: String) {
    HTML("HTML", "html", "text/html"),
    SVG("SVG", "svg", "image/svg+xml"),
    CSV("CSV", "csv", "text/csv"),
    JSON("JSON", "json", "application/json"),
    MARKDOWN("Markdown", "md", "text/markdown"),
    CODE("Code", "txt", "text/plain")
}

/**
 * One extractable artifact from a model reply: a fenced block whose language
 * maps to a previewable [kind]. [content] is the raw block body, exactly as
 * written, so Copy and Export/Save hand back the original bytes.
 */
data class Artifact(
    val id: String,
    val kind: ArtifactKind,
    val language: String,
    val title: String,
    val content: String
) {
    val fileExtension: String
        get() = when (kind) {
            ArtifactKind.CODE -> when (language.lowercase()) {
                "kotlin" -> "kt"
                "javascript" -> "js"
                "typescript" -> "ts"
                "python" -> "py"
                "c++" -> "cpp"
                "c#" -> "cs"
                else -> language.lowercase()
                    .takeIf { it.matches(Regex("[a-z0-9]{1,10}")) } ?: kind.fileExtension
            }
            else -> kind.fileExtension
        }

    val mimeType: String get() = kind.mimeType

    /** Suggested file name for Export/Save, derived from the title. */
    val suggestedFileName: String
        get() {
            val slug = title.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(48)
                .ifBlank { "artifact" }
            return "$slug.$fileExtension"
        }
}

/**
 * Pulls artifacts out of Markdown text. Only fenced blocks count — inline
 * code and unfenced text are left alone — and an unclosed fence (still
 * streaming) is not treated as an artifact yet.
 */
object ArtifactExtractor {

    private val fenceRegex = Regex(
        pattern = "^[ \\t]{0,3}(`{3,}|~{3,})[ \\t]*([A-Za-z0-9_+#.-]*)[^\\n]*\\n([\\s\\S]*?)\\n?[ \\t]{0,3}\\1[ \\t]*$",
        options = setOf(RegexOption.MULTILINE)
    )

    fun extract(markdown: String): List<Artifact> {
        if (markdown.isBlank()) return emptyList()
        return fenceRegex.findAll(markdown).mapIndexedNotNull { index, match ->
            val language = match.groupValues[2].trim().lowercase()
            val content = match.groupValues[3].trim('\n')
            if (content.isBlank()) return@mapIndexedNotNull null
            val kind = kindFor(language, content)
            Artifact(
                id = "artifact_${index}_${kind.name.lowercase()}",
                kind = kind,
                language = language.ifBlank { kind.name.lowercase() },
                title = titleFor(kind, language, content, index),
                content = content
            )
        }.toList()
    }

    fun kindFor(language: String, content: String): ArtifactKind = when (language.lowercase()) {
        "html", "htm", "xhtml" -> ArtifactKind.HTML
        "svg" -> ArtifactKind.SVG
        "csv", "tsv" -> ArtifactKind.CSV
        "json", "jsonc" -> ArtifactKind.JSON
        "md", "markdown" -> ArtifactKind.MARKDOWN
        "" -> sniffKind(content)
        else -> ArtifactKind.CODE
    }

    /** Language-less fences are sniffed so a bare `<svg …>` still previews. */
    private fun sniffKind(content: String): ArtifactKind {
        val head = content.trimStart().take(512).lowercase()
        return when {
            head.startsWith("<svg") || (head.startsWith("<?xml") && head.contains("<svg")) ->
                ArtifactKind.SVG
            head.startsWith("<!doctype html") || head.startsWith("<html") -> ArtifactKind.HTML
            (head.startsWith("{") && head.endsWith("}")) ||
                (head.startsWith("[") && head.endsWith("]")) -> ArtifactKind.JSON
            else -> ArtifactKind.CODE
        }
    }

    private fun titleFor(kind: ArtifactKind, language: String, content: String, index: Int): String {
        val fromContent = when (kind) {
            ArtifactKind.HTML, ArtifactKind.SVG ->
                Regex("(?is)<title>(.*?)</title>").find(content)?.groupValues?.get(1)?.trim()
            ArtifactKind.MARKDOWN ->
                content.lineSequence().firstOrNull { it.trimStart().startsWith("#") }
                    ?.trimStart('#', ' ')?.trim()
            ArtifactKind.CSV ->
                content.lineSequence().firstOrNull()?.split(',')?.firstOrNull()
                    ?.trim()?.trim('"')?.takeIf { it.isNotBlank() }?.let { "$it table" }
            else -> null
        }
        val label = when (kind) {
            ArtifactKind.CODE -> language.ifBlank { "code" }.replaceFirstChar { it.uppercase() } + " code"
            else -> kind.label + " artifact"
        }
        val title = fromContent?.takeIf { it.isNotBlank() } ?: label
        return if (index > 0 && fromContent.isNullOrBlank()) "$title ${index + 1}" else title
    }
}

/** RFC 4180-style CSV parsing: quoted fields, escaped quotes, CRLF, and
 *  newlines inside quotes. Ragged rows are kept as-is; the viewer pads. */
object CsvParser {

    fun parse(content: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val text = content.replace("\r\n", "\n").replace('\r', '\n')

        fun endField() {
            row += field.toString()
            field.clear()
        }
        fun endRow() {
            endField()
            if (row.size > 1 || row.firstOrNull()?.isNotEmpty() == true) rows += row
            row = mutableListOf()
        }

        while (i < text.length) {
            val c = text[i]
            when {
                inQuotes && c == '"' && i + 1 < text.length && text[i + 1] == '"' -> {
                    field.append('"')
                    i += 2
                }
                c == '"' && field.isEmpty() -> {
                    inQuotes = !inQuotes
                    i++
                }
                inQuotes && c == '"' -> {
                    inQuotes = false
                    i++
                }
                !inQuotes && c == ',' -> {
                    endField()
                    i++
                }
                !inQuotes && c == '\n' -> {
                    endRow()
                    i++
                }
                else -> {
                    field.append(c)
                    i++
                }
            }
        }
        if (field.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }
}

/** Pretty-printing for the JSON artifact preview; invalid JSON stays raw. */
object JsonPrettyPrinter {

    data class Result(val text: String, val isValid: Boolean, val errorMessage: String? = null)

    fun prettyPrint(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result(raw, isValid = false, errorMessage = "Empty JSON.")
        // org.json alone would call "{a:1}" valid (unquoted keys); check the
        // strict grammar first so invalid JSON is actually flagged.
        if (!StrictJson.isValid(trimmed)) {
            return Result(raw, isValid = false, errorMessage = "Invalid JSON.")
        }
        return runCatching {
            val pretty = when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                else -> return Result(
                    raw,
                    isValid = false,
                    errorMessage = "JSON artifacts must be an object or an array."
                )
            }
            Result(pretty, isValid = true)
        }.getOrElse { error ->
            Result(raw, isValid = false, errorMessage = error.message ?: "Invalid JSON.")
        }
    }
}
