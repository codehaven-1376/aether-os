package com.aetheros.app.brain

/**
 * Cross-app workflows (beat-Skydive limitation #7): a sequence that
 * spans apps — read/copy in A, carry the data, set/paste in B —
 * with checkpoint/resume so an interruption (call, OS kill, user
 * stop) resumes at the exact step instead of restarting, and a
 * per-app version+trust check before acting in each app (stale
 * learned memory is never trusted, owner order #1).
 *
 * Pure state machine + text checkpoint codec; the router executes
 * steps through the same identity/judge/gate path as single
 * commands. Handoff data is carried in memory only and redacted
 * from checkpoints beyond a short preview length check.
 */
enum class WorkflowStepKind {
    OPEN_APP, TAP, TYPE_HANDOFF, READ_HANDOFF, SCROLL_DOWN, BACK,
    WAIT_USER,
}

data class WorkflowStep(
    val kind: WorkflowStepKind,
    /** App label for OPEN_APP, element label for TAP, field for TYPE. */
    val target: String? = null,
    /** Package this step acts in, for version+trust checks. */
    val packageName: String? = null,
)

data class WorkflowCheckpoint(
    val workflowName: String,
    val stepIndex: Int,
    val handoffPreview: String,
    val completedSteps: Int,
    val savedAtMs: Long,
)

class CrossAppWorkflow(
    val name: String,
    val steps: List<WorkflowStep>,
) {
    var index: Int = 0
        private set
    var handoffData: String? = null
        private set
    var cancelled: Boolean = false
        private set
    val completed = ArrayList<String>()

    val current: WorkflowStep? get() = steps.getOrNull(index)
    val isDone: Boolean get() = index >= steps.size
    val progressText: String get() = "${completed.size}/${steps.size}"

    fun setHandoff(text: String) {
        // Bounded: handoff is a carried snippet, not a file transfer.
        handoffData = text.take(MAX_HANDOFF_CHARS)
    }

    fun markDone(note: String) {
        completed += note
        index++
    }

    fun cancel() {
        cancelled = true
    }

    /**
     * Trust gate before acting in an app: version must match what
     * memory was learned on and trust must clear the threshold.
     * Unknown version (0) never trusts.
     */
    fun mayActInApp(
        learnedVersionCode: Long,
        currentVersionCode: Long,
        trustScore: Float,
    ): Boolean {
        if (currentVersionCode == 0L) return false
        if (learnedVersionCode != currentVersionCode) return false
        return trustScore >= MIN_TRUST
    }

    fun checkpoint(nowMs: Long): WorkflowCheckpoint = WorkflowCheckpoint(
        workflowName = name,
        stepIndex = index,
        // Preview only: full handoff text is not persisted.
        handoffPreview = handoffData?.take(40).orEmpty(),
        completedSteps = completed.size,
        savedAtMs = nowMs,
    )

    /** Restore position from a checkpoint of the same workflow. */
    fun restore(checkpoint: WorkflowCheckpoint): Boolean {
        if (checkpoint.workflowName != name) return false
        if (checkpoint.stepIndex !in 0..steps.size) return false
        index = checkpoint.stepIndex
        completed.clear()
        repeat(checkpoint.completedSteps.coerceAtMost(index)) {
            completed += "resumed"
        }
        return true
    }

    companion object {
        const val MAX_HANDOFF_CHARS = 20_000
        const val MIN_TRUST = 0.6f

        /**
         * "Copy from A to B" shape: open A, read, open B, type the
         * carried text into the message/search field, then WAIT_USER
         * — sending is always the user's own step.
         */
        fun copyAcross(
            fromApp: String,
            toApp: String,
            fieldPurpose: String = "message",
        ): CrossAppWorkflow = CrossAppWorkflow(
            name = "copy:$fromApp->$toApp",
            steps = listOf(
                WorkflowStep(WorkflowStepKind.OPEN_APP, target = fromApp),
                WorkflowStep(WorkflowStepKind.READ_HANDOFF),
                WorkflowStep(WorkflowStepKind.OPEN_APP, target = toApp),
                WorkflowStep(
                    WorkflowStepKind.TYPE_HANDOFF, target = fieldPurpose,
                ),
                WorkflowStep(
                    WorkflowStepKind.WAIT_USER,
                    target = "send khud karen",
                ),
            ),
        )
    }
}

/** Line codec for checkpoints (filesDir persistence by the router). */
object WorkflowCheckpointCodec {

    fun encode(checkpoint: WorkflowCheckpoint): String = listOf(
        escape(checkpoint.workflowName),
        checkpoint.stepIndex.toString(),
        escape(checkpoint.handoffPreview),
        checkpoint.completedSteps.toString(),
        checkpoint.savedAtMs.toString(),
    ).joinToString("|")

    fun decode(line: String): WorkflowCheckpoint? {
        val parts = splitEscaped(line)
        if (parts.size != 5) return null
        return WorkflowCheckpoint(
            workflowName = parts[0],
            stepIndex = parts[1].toIntOrNull() ?: return null,
            handoffPreview = parts[2],
            completedSteps = parts[3].toIntOrNull() ?: return null,
            savedAtMs = parts[4].toLongOrNull() ?: return null,
        )
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\").replace("|", "\\|").replace("\n", "\\n")

    private fun splitEscaped(line: String): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '\\' && i + 1 < line.length) {
                when (line[i + 1]) {
                    'n' -> current.append('\n')
                    '|' -> current.append('|')
                    '\\' -> current.append('\\')
                    else -> current.append(line[i + 1])
                }
                i += 2
            } else if (ch == '|') {
                parts += current.toString()
                current.clear()
                i++
            } else {
                current.append(ch)
                i++
            }
        }
        parts += current.toString()
        return parts
    }
}
