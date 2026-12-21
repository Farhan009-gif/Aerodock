package com.example.data.json

/**
 * Strict JSON syntax check (RFC 8259 grammar, whole input, nothing trailing).
 *
 * org.json is deliberately lenient — JSONObject("{a:1}") and
 * JSONObject("{owner: farhan}") both parse, unquoted keys and all — so it
 * cannot answer "is this valid JSON?" for the artifact preview or the MCP
 * dry-run argument inspector, where telling the user their JSON is fine
 * when every real JSON parser would reject it is the whole failure mode.
 * Callers run this first, then hand the text to org.json for the value.
 */
object StrictJson {

    // Model-written artifacts can nest absurdly; cap recursion instead of
    // overflowing the stack on adversarial input.
    private const val MAX_DEPTH = 512

    fun isValid(raw: String): Boolean {
        val parser = Parser(raw)
        return parser.parseValue(depth = 0) && parser.atEndAfterWhitespace()
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEndAfterWhitespace(): Boolean {
            skipWhitespace()
            return pos == text.length
        }

        fun parseValue(depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            skipWhitespace()
            if (pos >= text.length) return false
            return when (text[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true")
                'f' -> parseLiteral("false")
                'n' -> parseLiteral("null")
                else -> parseNumber()
            }
        }

        private fun parseObject(depth: Int): Boolean {
            pos++ // '{'
            skipWhitespace()
            if (consume('}')) return true
            while (true) {
                skipWhitespace()
                if (!parseString()) return false
                skipWhitespace()
                if (!consume(':')) return false
                if (!parseValue(depth + 1)) return false
                skipWhitespace()
                if (consume('}')) return true
                if (!consume(',')) return false
            }
        }

        private fun parseArray(depth: Int): Boolean {
            pos++ // '['
            skipWhitespace()
            if (consume(']')) return true
            while (true) {
                if (!parseValue(depth + 1)) return false
                skipWhitespace()
                if (consume(']')) return true
                if (!consume(',')) return false
            }
        }

        private fun parseString(): Boolean {
            if (!consume('"')) return false
            while (pos < text.length) {
                val c = text[pos++]
                when {
                    c == '"' -> return true
                    c == '\\' -> {
                        if (pos >= text.length) return false
                        when (text[pos++]) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                            'u' -> {
                                if (pos + 4 > text.length) return false
                                repeat(4) {
                                    if (text[pos++] !in HEX_DIGITS) return false
                                }
                            }
                            else -> return false
                        }
                    }
                    c < ' ' -> return false // control chars must be escaped
                }
            }
            return false
        }

        private fun parseLiteral(literal: String): Boolean {
            if (!text.startsWith(literal, pos)) return false
            pos += literal.length
            return true
        }

        // -?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?
        private fun parseNumber(): Boolean {
            consume('-')
            if (pos >= text.length) return false
            when {
                text[pos] == '0' -> pos++
                text[pos] in '1'..'9' -> {
                    while (pos < text.length && text[pos].isDigit()) pos++
                }
                else -> return false
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || !text[pos].isDigit()) return false
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || !text[pos].isDigit()) return false
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            return true
        }

        private fun consume(c: Char): Boolean {
            if (pos < text.length && text[pos] == c) {
                pos++
                return true
            }
            return false
        }

        private fun skipWhitespace() {
            while (pos < text.length &&
                (text[pos] == ' ' || text[pos] == '\t' || text[pos] == '\n' || text[pos] == '\r')
            ) {
                pos++
            }
        }

        private companion object {
            val HEX_DIGITS: Set<Char> =
                (('0'..'9') + ('a'..'f') + ('A'..'F')).toSet()
        }
    }
}
