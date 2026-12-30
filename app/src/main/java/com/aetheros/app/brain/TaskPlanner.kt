package com.aetheros.app.brain

/**
 * Multi-step brain (beat-Skydive limitation #1): a goal becomes an
 * ordered plan of subgoals, each with a precondition the executor can
 * check and a postcondition that proves the step worked. Failure
 * replans with a deterministic alternative instead of blind retry;
 * a stop meaning cancels the whole plan.
 *
 * Two planners, same output shape:
 *  - [planOffline]: deterministic decomposition of natural clauses
 *    (Urdu script / Roman Urdu / English, "phir / then / and then"
 *    sequencing, open->tap->type patterns). No model, no network.
 *  - [parseLlmPlan]: strict JSON from a swarm/local model. Unknown
 *    actions, destructive/payment steps, or malformed JSON reject
 *    the whole plan (fail closed) — a model can never smuggle a
 *    send/pay/delete step past the planner.
 */
enum class PlanAction {
    OPEN_APP, TAP, TYPE, SCROLL_DOWN, SCROLL_UP, BACK, HOME,
    READ_SCREEN, WAIT_USER, ANSWER,
}

data class PlanStep(
    val action: PlanAction,
    /** App name / tap label / field purpose, by meaning. */
    val target: String? = null,
    /** Text to type: only ever a value the user provided. */
    val value: String? = null,
    val precondition: String,
    val postcondition: String,
)

enum class PlanState { RUNNING, DONE, FAILED, CANCELLED, WAITING_USER }

data class TaskPlan(
    val goal: String,
    val steps: List<PlanStep>,
    val index: Int = 0,
    val state: PlanState = PlanState.RUNNING,
    val replans: Int = 0,
    val completed: List<String> = emptyList(),
) {
    val current: PlanStep? get() = steps.getOrNull(index)
    val progressText: String
        get() = "${completed.size}/${steps.size}"
}

object TaskPlanner {

    const val MAX_STEPS = 12
    const val MAX_REPLANS = 3

    private val sequenceSplit = Regex(
        "(?i)\\s+(?:phir|then|and then|us ke baad|iske baad|پھر|اس کے بعد)\\s+|\\s*;\\s*",
    )

    /**
     * Deterministic offline plan, or null when the goal is a single
     * simple command the router already handles directly, or when
     * meaning is too unclear to plan honestly.
     */
    fun planOffline(goal: String): TaskPlan? {
        val clauses = goal.split(sequenceSplit)
            .map { it.trim().trim(',', '.') }
            .filter { it.isNotEmpty() }
        if (clauses.size < 2) return singlePatternPlan(goal.trim())
        val steps = ArrayList<PlanStep>()
        for (clause in clauses) {
            steps += clauseSteps(clause) ?: return null
            if (steps.size > MAX_STEPS) return null
        }
        if (steps.size < 2) return null
        return TaskPlan(goal = goal.trim(), steps = steps)
    }

    /** One-clause goals that still need a plan (search/message shape). */
    private fun singlePatternPlan(goal: String): TaskPlan? {
        val lower = goal.lowercase()
        // "<app> mein <query> search karo" / "search <query> in <app>"
        val searchUrdu = Regex(
            "(?i)^(.+?)\\s+(?:mein|main|par|میں)\\s+(.+?)\\s+" +
                "(?:search|talash|dhundo|ڈھونڈو|تلاش)(?:\\s+karo|\\s+kar do)?$",
        ).matchEntire(goal)
        if (searchUrdu != null) {
            val app = searchUrdu.groupValues[1].trim()
            val query = searchUrdu.groupValues[2].trim()
            return searchPlan(goal, app, query)
        }
        val searchEn = Regex(
            "(?i)^search\\s+(?:for\\s+)?(.+?)\\s+in\\s+(.+)$",
        ).matchEntire(goal)
        if (searchEn != null) {
            return searchPlan(
                goal,
                searchEn.groupValues[2].trim(),
                searchEn.groupValues[1].trim(),
            )
        }
        // Long reading: "ye page parho / read this article"
        if (lower.contains("parho") || lower.contains("پڑھو") ||
            lower.startsWith("read ") || lower.contains("poora parho") ||
            lower.contains("sara parho")
        ) {
            return TaskPlan(
                goal = goal,
                steps = listOf(
                    PlanStep(
                        PlanAction.READ_SCREEN,
                        precondition = "screen visible",
                        postcondition = "text collected to end or cap",
                    ),
                    PlanStep(
                        PlanAction.ANSWER,
                        precondition = "collected text present",
                        postcondition = "answer from collected text only",
                    ),
                ),
            )
        }
        return null
    }

    private fun searchPlan(goal: String, app: String, query: String): TaskPlan =
        TaskPlan(
            goal = goal,
            steps = listOf(
                PlanStep(
                    PlanAction.OPEN_APP, target = app,
                    precondition = "app installed",
                    postcondition = "$app in foreground",
                ),
                PlanStep(
                    PlanAction.TAP, target = "search",
                    precondition = "$app foreground",
                    postcondition = "search field focused",
                ),
                PlanStep(
                    PlanAction.TYPE, target = "search", value = query,
                    precondition = "search field editable",
                    postcondition = "field contains query",
                ),
                PlanStep(
                    PlanAction.READ_SCREEN,
                    precondition = "results visible",
                    postcondition = "results text collected",
                ),
            ),
        )

    /** Steps for one clause, or null when the clause is unclear. */
    private fun clauseSteps(clause: String): List<PlanStep>? {
        val lower = clause.lowercase()
        // Destructive/send clauses never enter a plan: the user step.
        if (isDestructiveClause(lower)) {
            return listOf(
                PlanStep(
                    PlanAction.WAIT_USER, target = clause,
                    precondition = "prepared by agent",
                    postcondition = "user does this step personally",
                ),
            )
        }
        openTarget(clause)?.let { app ->
            return listOf(
                PlanStep(
                    PlanAction.OPEN_APP, target = app,
                    precondition = "app installed",
                    postcondition = "$app in foreground",
                ),
            )
        }
        tapTarget(clause)?.let { label ->
            return listOf(
                PlanStep(
                    PlanAction.TAP, target = label,
                    precondition = "element visible or groundable",
                    postcondition = "screen changed after tap",
                ),
            )
        }
        typeStep(clause)?.let { return listOf(it) }
        return when {
            lower.contains("neeche") || lower.contains("نیچے") ||
                lower.contains("scroll down") -> listOf(
                PlanStep(
                    PlanAction.SCROLL_DOWN,
                    precondition = "scrollable screen",
                    postcondition = "content moved",
                ),
            )
            lower.contains("upar") || lower.contains("اوپر") ||
                lower.contains("scroll up") -> listOf(
                PlanStep(
                    PlanAction.SCROLL_UP,
                    precondition = "scrollable screen",
                    postcondition = "content moved",
                ),
            )
            lower.contains("wapas") || lower.contains("واپس") ||
                lower == "back" || lower.contains("go back") -> listOf(
                PlanStep(
                    PlanAction.BACK,
                    precondition = "not on home",
                    postcondition = "previous screen",
                ),
            )
            lower.contains("home") || lower.contains("ہوم") -> listOf(
                PlanStep(
                    PlanAction.HOME,
                    precondition = "any screen",
                    postcondition = "home screen",
                ),
            )
            lower.contains("parho") || lower.contains("پڑھو") ||
                lower.startsWith("read") -> listOf(
                PlanStep(
                    PlanAction.READ_SCREEN,
                    precondition = "screen visible",
                    postcondition = "text collected",
                ),
            )
            else -> null
        }
    }

    private fun openTarget(clause: String): String? {
        val patterns = listOf(
            Regex("(?i)^(?:open|launch|start)\\s+(?:the\\s+)?(.+)$"),
            Regex("(?i)^(.+?)\\s+(?:kholo|khol do|open karo|open kar do|" +
                "chalao|launch karo|shuru karo|کھولو|کھول دو|چلاؤ)$"),
        )
        for (pattern in patterns) {
            pattern.matchEntire(clause.trim())?.let {
                return it.groupValues[1].trim().takeIf { t -> t.isNotEmpty() }
            }
        }
        return null
    }

    private fun tapTarget(clause: String): String? {
        val patterns = listOf(
            Regex("(?i)^(?:tap|press|click|select|choose)\\s+(?:on\\s+)?(.+)$"),
            Regex("(?i)^(.+?)\\s+(?:dabao|daba do|press karo|click karo|" +
                "par click karo|par tap karo|select karo|دباؤ|دبا دو)$"),
        )
        for (pattern in patterns) {
            pattern.matchEntire(clause.trim())?.let {
                return it.groupValues[1].trim()
                    .removeSuffix(" wala button").trim()
                    .takeIf { t -> t.isNotEmpty() }
            }
        }
        return null
    }

    private fun typeStep(clause: String): PlanStep? {
        // "likho <text>" / "type <text>" / "<field> mein <text> likho"
        val fieldPattern = Regex(
            "(?i)^(.+?)\\s+(?:mein|main|میں)\\s+(.+?)\\s+" +
                "(?:likho|likh do|type karo|لکھو)$",
        ).matchEntire(clause.trim())
        if (fieldPattern != null) {
            return PlanStep(
                PlanAction.TYPE,
                target = fieldPattern.groupValues[1].trim(),
                value = fieldPattern.groupValues[2].trim(),
                precondition = "field editable and not protected",
                postcondition = "field contains typed value",
            )
        }
        val plain = Regex(
            "(?i)^(?:likho|type|write|لکھو)\\s+(.+)$",
        ).matchEntire(clause.trim()) ?: return null
        return PlanStep(
            PlanAction.TYPE, target = "message",
            value = plain.groupValues[1].trim(),
            precondition = "editable field focused, not protected",
            postcondition = "field contains typed value",
        )
    }

    private fun isDestructiveClause(lower: String): Boolean =
        listOf(
            "bhejo", "bhej do", "send", "delete", "mitao", "hatao",
            "pay", "payment", "transfer", "بھیجو", "حذف", "مٹاؤ",
        ).any { lower.contains(it) }

    /**
     * Strict LLM plan parse. Expected shape:
     * {"steps":[{"action":"open_app","target":"WhatsApp"},
     *           {"action":"tap","target":"Search"},
     *           {"action":"type","target":"search","value":"..."}]}
     * Any unknown/destructive action, >[MAX_STEPS] steps, or malformed
     * JSON returns null (fail closed). Hand-rolled on purpose: pure
     * Kotlin, unit-testable, no Android org.json stub.
     */
    fun parseLlmPlan(goal: String, raw: String?): TaskPlan? {
        if (raw.isNullOrBlank()) return null
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val body = raw.substring(start, end + 1)
        val objects = extractObjects(body) ?: return null
        if (objects.isEmpty() || objects.size > MAX_STEPS) return null
        val steps = ArrayList<PlanStep>()
        for (obj in objects) {
            val actionName = stringField(obj, "action")?.lowercase()
                ?: return null
            val action = when (actionName) {
                "open_app" -> PlanAction.OPEN_APP
                "tap" -> PlanAction.TAP
                "type" -> PlanAction.TYPE
                "scroll_down" -> PlanAction.SCROLL_DOWN
                "scroll_up" -> PlanAction.SCROLL_UP
                "back" -> PlanAction.BACK
                "home" -> PlanAction.HOME
                "read_screen" -> PlanAction.READ_SCREEN
                "wait_user" -> PlanAction.WAIT_USER
                "answer" -> PlanAction.ANSWER
                // send/pay/delete/login/captcha etc: whole plan dies.
                else -> return null
            }
            val target = stringField(obj, "target")?.takeIf { it.isNotBlank() }
            val value = stringField(obj, "value")?.takeIf { it.isNotBlank() }
            if ((action == PlanAction.OPEN_APP || action == PlanAction.TAP) &&
                target == null
            ) {
                return null
            }
            if (action == PlanAction.TYPE && value == null) return null
            if (target != null && isDestructiveClause(target.lowercase()) &&
                action == PlanAction.TAP
            ) {
                return null
            }
            steps += PlanStep(
                action = action, target = target, value = value,
                precondition = stringField(obj, "precondition")
                    ?: defaultPrecondition(action),
                postcondition = stringField(obj, "postcondition")
                    ?: defaultPostcondition(action),
            )
        }
        return TaskPlan(goal = goal, steps = steps)
    }

    private fun defaultPrecondition(action: PlanAction): String =
        when (action) {
            PlanAction.OPEN_APP -> "app installed"
            PlanAction.TAP -> "element visible or groundable"
            PlanAction.TYPE -> "field editable and not protected"
            PlanAction.SCROLL_DOWN, PlanAction.SCROLL_UP -> "scrollable screen"
            PlanAction.BACK -> "not on home"
            PlanAction.HOME -> "any screen"
            PlanAction.READ_SCREEN -> "screen visible"
            PlanAction.WAIT_USER -> "prepared by agent"
            PlanAction.ANSWER -> "information collected"
        }

    private fun defaultPostcondition(action: PlanAction): String =
        when (action) {
            PlanAction.OPEN_APP -> "app in foreground"
            PlanAction.TAP -> "screen changed after tap"
            PlanAction.TYPE -> "field contains typed value"
            PlanAction.SCROLL_DOWN, PlanAction.SCROLL_UP -> "content moved"
            PlanAction.BACK -> "previous screen"
            PlanAction.HOME -> "home screen"
            PlanAction.READ_SCREEN -> "text collected"
            PlanAction.WAIT_USER -> "user does this step personally"
            PlanAction.ANSWER -> "answer given"
        }

    /** Top-level objects inside the "steps" array, brace-matched. */
    private fun extractObjects(body: String): List<String>? {
        val stepsAt = body.indexOf("\"steps\"")
        if (stepsAt < 0) return null
        val arrayStart = body.indexOf('[', stepsAt)
        val arrayEnd = body.lastIndexOf(']')
        if (arrayStart < 0 || arrayEnd <= arrayStart) return null
        val array = body.substring(arrayStart + 1, arrayEnd)
        val objects = ArrayList<String>()
        var depth = 0
        var objStart = -1
        var inString = false
        var escaped = false
        for (i in array.indices) {
            val ch = array[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) objStart = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth < 0) return null
                    if (depth == 0 && objStart >= 0) {
                        objects += array.substring(objStart, i + 1)
                        objStart = -1
                    }
                }
            }
        }
        if (depth != 0 || inString) return null
        return objects
    }

    private fun stringField(obj: String, field: String): String? {
        val pattern = Regex(
            "\"" + Regex.escape(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"",
        )
        val match = pattern.find(obj) ?: return null
        return unescapeJson(match.groupValues[1])
    }

    private fun unescapeJson(value: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (val next = value[i + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'u' -> {
                        val hex = value.substring(
                            i + 2, minOf(i + 6, value.length),
                        )
                        hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                        i += 4
                    }
                    else -> out.append(next)
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    // -- plan execution state machine ------------------------------------

    fun markSuccess(plan: TaskPlan, note: String): TaskPlan {
        val nextIndex = plan.index + 1
        val done = nextIndex >= plan.steps.size
        return plan.copy(
            index = nextIndex,
            state = if (done) PlanState.DONE else PlanState.RUNNING,
            completed = plan.completed + note,
        )
    }

    /**
     * Step failed: replan with a deterministic alternative, or fail
     * honestly after [MAX_REPLANS]. Alternatives: tap not found ->
     * scroll then tap again; open failed -> home then open; type
     * failed -> tap field then type.
     */
    fun markFailure(plan: TaskPlan, reason: String): TaskPlan {
        val step = plan.current
            ?: return plan.copy(state = PlanState.FAILED)
        if (plan.replans >= MAX_REPLANS) {
            return plan.copy(
                state = PlanState.FAILED,
                completed = plan.completed + "fail: $reason",
            )
        }
        val alternative: List<PlanStep> = when (step.action) {
            PlanAction.TAP -> listOf(
                PlanStep(
                    PlanAction.SCROLL_DOWN,
                    precondition = "scrollable screen",
                    postcondition = "content moved",
                ),
                step,
            )
            PlanAction.OPEN_APP -> listOf(
                PlanStep(
                    PlanAction.HOME,
                    precondition = "any screen",
                    postcondition = "home screen",
                ),
                step,
            )
            PlanAction.TYPE -> listOf(
                PlanStep(
                    PlanAction.TAP, target = step.target ?: "search",
                    precondition = "field visible",
                    postcondition = "field focused",
                ),
                step,
            )
            else -> return plan.copy(
                state = PlanState.FAILED,
                completed = plan.completed + "fail: $reason",
            )
        }
        val newSteps = plan.steps.subList(0, plan.index) + alternative +
            plan.steps.subList(plan.index + 1, plan.steps.size)
        if (newSteps.size > MAX_STEPS + MAX_REPLANS * 2) {
            return plan.copy(state = PlanState.FAILED)
        }
        return plan.copy(
            steps = newSteps,
            replans = plan.replans + 1,
            state = PlanState.RUNNING,
            completed = plan.completed + "replan: $reason",
        )
    }

    /** Stop meaning: whole plan cancels, wherever it stands. */
    fun cancel(plan: TaskPlan): TaskPlan =
        plan.copy(state = PlanState.CANCELLED)
}
