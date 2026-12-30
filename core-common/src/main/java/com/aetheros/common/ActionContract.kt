package com.aetheros.common

/** Screen bounds in pixels. */
data class Bounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isValid: Boolean get() = width > 0 && height > 0 && left >= 0 && top >= 0
}

enum class GestureType {
    CLICK, LONG_CLICK, SWIPE_UP, SWIPE_DOWN, BACK, HOME,
}

enum class ActionSource {
    REFLEX, GRAPH, LOCAL_LLM, CLOUD_SWARM, VOICE, USER,
}

enum class PostconditionType {
    HASH_CHANGED, ANY_CHANGE, TEXT_PRESENT, TEXT_ABSENT,
    NODE_GONE, PACKAGE_CHANGED, PACKAGE_EQUALS,
}

data class Postcondition(
    val type: PostconditionType,
    val expectedText: String? = null,
    val expectedPackage: String? = null,
    val timeoutMs: Long = 3_000L,
)

data class ActionPlan(
    val schemaVersion: Int,
    val requestId: String,
    val tsMs: Long,
    val expiryMs: Long,
    val packageName: String,
    val screenHashBefore: Long,
    val expectedPostcondition: Postcondition,
    val gesture: GestureType,
    val targetBounds: Bounds?,
    val source: ActionSource,
    val confidence: Double,
    val verifiedPreBounds: Boolean,
    val errorCode: String? = null,
    val fallbackAction: String? = null,
)

/**
 * The inter-layer action contract. Pure Kotlin (no org.json) so the exact
 * same parser runs in unit tests, the reflex gate and the LLM output path.
 * Wire format is snake_case JSON; gesture/source spellings match the GBNF
 * grammar in core-jni-llm (tap, long_press, swipe_up, swipe_down, back,
 * home / reflex, local_llm, cloud_swarm, user).
 */
object ActionContract {

    const val SCHEMA_VERSION = 1

    fun validate(plan: ActionPlan): List<String> {
        val errors = mutableListOf<String>()
        if (plan.schemaVersion != SCHEMA_VERSION) {
            errors += "unsupported schema_version ${plan.schemaVersion}"
        }
        if (plan.requestId.isBlank()) errors += "request_id is blank"
        if (plan.packageName.isBlank()) errors += "package_name is blank"
        if (plan.expiryMs <= plan.tsMs) errors += "expiry_ms must be after ts_ms"
        if (plan.confidence < 0.0 || plan.confidence > 1.0) {
            errors += "confidence ${plan.confidence} outside 0..1"
        }
        val targeted = plan.gesture == GestureType.CLICK ||
            plan.gesture == GestureType.LONG_CLICK ||
            plan.gesture == GestureType.SWIPE_UP ||
            plan.gesture == GestureType.SWIPE_DOWN
        if (targeted) {
            val bounds = plan.targetBounds
            if (bounds == null) {
                errors += "target_bounds required for ${plan.gesture}"
            } else if (!bounds.isValid) {
                errors += "target_bounds invalid: $bounds"
            }
        }
        if (plan.expectedPostcondition.timeoutMs <= 0) {
            errors += "postcondition timeout_ms must be positive"
        }
        return errors
    }

    fun fromJson(json: String): ActionPlan? {
        val root = MiniJson.parse(json) as? Map<*, *> ?: return null
        fun str(key: String): String? = root[key] as? String
        fun long(key: String): Long? = (root[key] as? Number)?.toLong()
        fun bool(key: String): Boolean? = root[key] as? Boolean

        val gesture = when (str("gesture")?.lowercase()) {
            "tap", "click" -> GestureType.CLICK
            "long_press", "long_click" -> GestureType.LONG_CLICK
            "swipe_up", "swipe" -> GestureType.SWIPE_UP
            "swipe_down", "scroll" -> GestureType.SWIPE_DOWN
            "back" -> GestureType.BACK
            "home" -> GestureType.HOME
            else -> return null
        }
        val source = when (str("source")?.lowercase()) {
            "reflex" -> ActionSource.REFLEX
            "graph" -> ActionSource.GRAPH
            "local_llm" -> ActionSource.LOCAL_LLM
            "cloud_swarm" -> ActionSource.CLOUD_SWARM
            "voice" -> ActionSource.VOICE
            "user" -> ActionSource.USER
            else -> return null
        }
        val boundsMap = root["target_bounds"] as? Map<*, *>
        val bounds = boundsMap?.let {
            val left = (it["left"] as? Number)?.toInt() ?: return null
            val top = (it["top"] as? Number)?.toInt() ?: return null
            val right = (it["right"] as? Number)?.toInt() ?: return null
            val bottom = (it["bottom"] as? Number)?.toInt() ?: return null
            Bounds(left, top, right, bottom)
        }
        return ActionPlan(
            schemaVersion = long("schema_version")?.toInt() ?: return null,
            requestId = str("request_id") ?: return null,
            tsMs = long("ts_ms") ?: return null,
            expiryMs = long("expiry_ms") ?: return null,
            packageName = str("package_name") ?: return null,
            screenHashBefore = long("screen_hash_before") ?: 0L,
            expectedPostcondition = parsePostcondition(root["expected_postcondition"]),
            gesture = gesture,
            targetBounds = bounds,
            source = source,
            confidence = (root["confidence"] as? Number)?.toDouble() ?: return null,
            verifiedPreBounds = bool("verified_pre_bounds") ?: false,
            errorCode = str("error_code"),
            fallbackAction = str("fallback_action"),
        )
    }

    private fun parsePostcondition(raw: Any?): Postcondition {
        when (raw) {
            is Map<*, *> -> {
                val type = PostconditionType.entries.firstOrNull {
                    it.name.equals(raw["type"] as? String, ignoreCase = true)
                } ?: PostconditionType.ANY_CHANGE
                return Postcondition(
                    type = type,
                    expectedText = raw["expected_text"] as? String,
                    expectedPackage = raw["expected_package"] as? String,
                    timeoutMs = (raw["timeout_ms"] as? Number)?.toLong() ?: 3_000L,
                )
            }
            is String -> {
                val known = PostconditionType.entries.firstOrNull {
                    it.name.equals(raw, ignoreCase = true)
                }
                return if (known != null) {
                    Postcondition(known)
                } else {
                    Postcondition(PostconditionType.TEXT_PRESENT, expectedText = raw)
                }
            }
            else -> return Postcondition(PostconditionType.ANY_CHANGE)
        }
    }

    fun toJson(plan: ActionPlan): String {
        val gesture = when (plan.gesture) {
            GestureType.CLICK -> "tap"
            GestureType.LONG_CLICK -> "long_press"
            GestureType.SWIPE_UP -> "swipe_up"
            GestureType.SWIPE_DOWN -> "swipe_down"
            GestureType.BACK -> "back"
            GestureType.HOME -> "home"
        }
        val source = plan.source.name.lowercase()
        val post = plan.expectedPostcondition
        val postJson = if (post.type == PostconditionType.TEXT_PRESENT && post.expectedText != null) {
            quote(post.expectedText)
        } else {
            quote(post.type.name.lowercase())
        }
        val boundsJson = plan.targetBounds?.let {
            """{"left":${it.left},"top":${it.top},"right":${it.right},"bottom":${it.bottom}}"""
        } ?: "null"
        return buildString {
            append('{')
            append("\"schema_version\":").append(plan.schemaVersion).append(',')
            append("\"request_id\":").append(quote(plan.requestId)).append(',')
            append("\"ts_ms\":").append(plan.tsMs).append(',')
            append("\"expiry_ms\":").append(plan.expiryMs).append(',')
            append("\"package_name\":").append(quote(plan.packageName)).append(',')
            append("\"screen_hash_before\":").append(plan.screenHashBefore).append(',')
            append("\"expected_postcondition\":").append(postJson).append(',')
            append("\"gesture\":").append(quote(gesture)).append(',')
            append("\"target_bounds\":").append(boundsJson).append(',')
            append("\"source\":").append(quote(source)).append(',')
            append("\"confidence\":").append(plan.confidence).append(',')
            append("\"verified_pre_bounds\":").append(plan.verifiedPreBounds)
            plan.errorCode?.let { append(",\"error_code\":").append(quote(it)) }
            plan.fallbackAction?.let { append(",\"fallback_action\":").append(quote(it)) }
            append('}')
        }
    }

    private fun quote(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}

/** Minimal JSON parser: objects, arrays, strings, numbers, booleans, null. */
internal object MiniJson {

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value() ?: return null
        parser.ws()
        return if (parser.atEnd()) value else null
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun ws() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        fun value(): Any? {
            ws()
            if (atEnd()) return null
            return when (text[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!text.startsWith(word, pos)) return null
            pos += word.length
            return result
        }

        private fun obj(): Map<String, Any?>? {
            pos++ // {
            val map = mutableMapOf<String, Any?>()
            ws()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                ws()
                val key = string() ?: return null
                ws()
                if (atEnd() || text[pos] != ':') return null
                pos++
                val value = value()
                if (value == null && !text.startsWith("null", pos - 4)) {
                    // value() already advanced; distinguish parse failure by
                    // checking the raw token was not a literal null.
                    // Simpler: accept null values; structural errors still
                    // surface as missing required fields in fromJson.
                }
                map[key] = value
                ws()
                if (atEnd()) return null
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
        }

        private fun arr(): List<Any?>? {
            pos++ // [
            val list = mutableListOf<Any?>()
            ws()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += value()
                ws()
                if (atEnd()) return null
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return null
                }
            }
        }

        private fun string(): String? {
            if (atEnd() || text[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (!atEnd()) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) return null
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) return null
                                val hex = text.substring(pos, pos + 4)
                                sb.append(hex.toIntOrNull(16)?.toChar() ?: return null)
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }

        private fun number(): Number? {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            var sawDigit = false
            var isDouble = false
            while (!atEnd() && (text[pos].isDigit() || text[pos] in ".eE+-")) {
                if (text[pos].isDigit()) sawDigit = true
                if (text[pos] in ".eE") isDouble = true
                pos++
            }
            if (!sawDigit) return null
            val raw = text.substring(start, pos)
            return if (isDouble) raw.toDoubleOrNull() else raw.toLongOrNull()
        }
    }
}
