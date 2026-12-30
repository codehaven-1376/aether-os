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

/**
 * Identity actions only. Owner order: coordinates are not trusted,
 * not even as a fallback — so there is no swipe/tap-at-x,y action in
 * this contract at all. CLICK means "the identified element performs
 * its own click"; SCROLL_* means "the identified scrollable node
 * performs its own scroll".
 */
enum class GestureType {
    CLICK, LONG_CLICK, SCROLL_FORWARD, SCROLL_BACKWARD, BACK, HOME, RECENTS,
}

/**
 * Who the target element is — never where it is. A plan carries this
 * identity and the reflex layer re-resolves the live node at act
 * time; no x/y exists anywhere in a plan.
 */
data class TargetIdentity(
    val viewId: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val className: String? = null,
) {
    val label: String?
        get() = text?.trim()?.takeIf { it.isNotEmpty() }
            ?: contentDescription?.trim()?.takeIf { it.isNotEmpty() }

    /** True when at least one stable identity field is present. */
    val hasIdentity: Boolean
        get() = !viewId.isNullOrBlank() || label != null ||
            !className.isNullOrBlank()

    /** Stable cache signature (identity only, no position). */
    fun signature(): String =
        listOf(viewId, label, className)
            .joinToString("|") { it?.trim()?.lowercase() ?: "" }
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
    val targetIdentity: TargetIdentity?,
    val source: ActionSource,
    val confidence: Double,
    val verifiedIdentity: Boolean,
    val errorCode: String? = null,
    val fallbackAction: String? = null,
)

/**
 * The inter-layer action contract. Pure Kotlin (no org.json) so the exact
 * same parser runs in unit tests, the reflex gate and the LLM output path.
 * Wire format is snake_case JSON; gesture/source spellings match the GBNF
 * grammar in core-jni-llm (tap, long_press, scroll_down, scroll_up, back,
 * home, recents / reflex, local_llm, cloud_swarm, user). A plan carrying
 * target_bounds is refused outright: coordinates are not an action.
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
        if (plan.gesture == GestureType.CLICK ||
            plan.gesture == GestureType.LONG_CLICK
        ) {
            val identity = plan.targetIdentity
            if (identity == null || !identity.hasIdentity) {
                errors += "target_identity required for ${plan.gesture}"
            }
            if (!plan.verifiedIdentity) {
                errors += "identity not verified for ${plan.gesture}"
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
            "scroll_down", "scroll_forward" -> GestureType.SCROLL_FORWARD
            "scroll_up", "scroll_backward" -> GestureType.SCROLL_BACKWARD
            "back" -> GestureType.BACK
            "home" -> GestureType.HOME
            "recents" -> GestureType.RECENTS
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
        // Zero-coordinate law: a coordinate plan is not a plan.
        if (root.containsKey("target_bounds")) return null
        val identityMap = root["target_identity"] as? Map<*, *>
        val identity = identityMap?.let {
            TargetIdentity(
                viewId = it["view_id"] as? String,
                text = it["text"] as? String,
                contentDescription = it["content_description"] as? String,
                className = it["class_name"] as? String,
            )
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
            targetIdentity = identity,
            source = source,
            confidence = (root["confidence"] as? Number)?.toDouble() ?: return null,
            verifiedIdentity = bool("verified_identity") ?: false,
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
            GestureType.SCROLL_FORWARD -> "scroll_down"
            GestureType.SCROLL_BACKWARD -> "scroll_up"
            GestureType.BACK -> "back"
            GestureType.HOME -> "home"
            GestureType.RECENTS -> "recents"
        }
        val source = plan.source.name.lowercase()
        val post = plan.expectedPostcondition
        val postJson = if (post.type == PostconditionType.TEXT_PRESENT && post.expectedText != null) {
            quote(post.expectedText)
        } else {
            quote(post.type.name.lowercase())
        }
        val identityJson = plan.targetIdentity?.let { id ->
            buildString {
                append('{')
                var first = true
                fun field(name: String, value: String?) {
                    if (value == null) return
                    if (!first) append(',')
                    first = false
                    append(quote(name)).append(':').append(quote(value))
                }
                field("view_id", id.viewId)
                field("text", id.text)
                field("content_description", id.contentDescription)
                field("class_name", id.className)
                append('}')
            }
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
            append("\"target_identity\":").append(identityJson).append(',')
            append("\"source\":").append(quote(source)).append(',')
            append("\"confidence\":").append(plan.confidence).append(',')
            append("\"verified_identity\":").append(plan.verifiedIdentity)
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
