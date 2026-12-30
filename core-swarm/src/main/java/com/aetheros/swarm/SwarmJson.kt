package com.aetheros.swarm

/**
 * Minimal JSON helpers for the OpenAI-compatible chat shape — just enough
 * to build a request and pull `choices[0].message.content` back out,
 * without pulling a JSON library into this module. Internal, but visible
 * to this module's unit tests.
 */
internal object SwarmJson {

    /**
     * Escapes [value] for embedding inside a JSON string literal.
     * The surrounding quotes are NOT included.
     */
    fun escape(value: String): String {
        val out = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> {
                    if (ch < ' ') {
                        out.append("\\u%04x".format(ch.code))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        return out.toString()
    }

    /**
     * Extracts the first `"content"` string value from a chat-completions
     * response body, unescaping JSON escapes. Returns null when there is
     * no such field (error bodies, malformed JSON, ...).
     */
    fun extractContent(json: String): String? = extractStringField(json, "content")

    /** Extracts the first `"message"` string value (provider error text). */
    fun extractMessage(json: String): String? = extractStringField(json, "message")

    private fun extractStringField(json: String, field: String): String? {
        val key = "\"$field\""
        var searchFrom = 0
        while (true) {
            val keyIndex = json.indexOf(key, searchFrom)
            if (keyIndex < 0) return null
            var i = keyIndex + key.length
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != ':') {
                searchFrom = keyIndex + key.length
                continue
            }
            i++
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != '"') {
                // Value is not a string (e.g. an object); keep looking.
                searchFrom = keyIndex + key.length
                continue
            }
            i++ // opening quote
            val out = StringBuilder()
            while (i < json.length) {
                val ch = json[i]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' && i + 1 < json.length -> {
                        when (val esc = json[i + 1]) {
                            '"' -> { out.append('"'); i += 2 }
                            '\\' -> { out.append('\\'); i += 2 }
                            '/' -> { out.append('/'); i += 2 }
                            'n' -> { out.append('\n'); i += 2 }
                            'r' -> { out.append('\r'); i += 2 }
                            't' -> { out.append('\t'); i += 2 }
                            'b' -> { out.append('\b'); i += 2 }
                            'f' -> { out.append('\u000C'); i += 2 }
                            'u' -> {
                                val hex = json.substring(
                                    i + 2,
                                    minOf(i + 6, json.length),
                                )
                                val code = hex.toIntOrNull(16)
                                if (code != null && hex.length == 4) {
                                    out.append(code.toChar())
                                    i += 6
                                } else {
                                    out.append('u')
                                    i += 2
                                }
                            }
                            else -> { out.append(esc); i += 2 }
                        }
                    }
                    else -> { out.append(ch); i++ }
                }
            }
            return null // unterminated string
        }
    }
}
