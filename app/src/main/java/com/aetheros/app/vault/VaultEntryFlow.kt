package com.aetheros.app.vault

/**
 * Secure-entry flow (pure state machine, tested), 2 lock types
 * (owner order: "2 locks hon app/web").
 *
 * WEB (`vault add web <url>`): username/email/number, password,
 * optional PIN, fingerprint opt-in.
 * APP (`vault add app <name>`): only the app name, then the user
 * chooses drawn pattern OR password OR PIN. Pattern is drawn on
 * the 3x3 grid UI twice (confirm); typed dot numbers are a
 * masked fallback. Pattern entries are always fingerprint-bound.
 *
 * Legacy `vault add <label>` still works: domain label = WEB,
 * anything else = APP. While active every message is redacted
 * from chat history and secret input is masked. Values are
 * handed to the store once at completion, never echoed.
 */
class VaultEntryFlow {

    enum class Step {
        IDENTIFIER, PASSWORD, APP_PIN, UNLOCK_CHOICE,
        PATTERN_DRAW, PATTERN_CONFIRM, FINGERPRINT_OPT_IN,
    }

    var appLabel: String? = null
        private set
    var kind: VaultLockKind? = null
        private set
    var step: Step? = null
        private set

    private var username: String = ""
    private var password: String = ""
    private var pin: String = ""
    private var unlockMethod: VaultUnlockMethod? = null
    private val patternCapture = PatternCapture()

    val active: Boolean get() = step != null

    /** True while the chat input must mask typed characters. */
    val maskInput: Boolean get() =
        step == Step.PASSWORD || step == Step.APP_PIN ||
            step == Step.PATTERN_DRAW || step == Step.PATTERN_CONFIRM

    /** True while the 3x3 draw grid must be shown in chat UI. */
    val patternCaptureActive: Boolean get() =
        step == Step.PATTERN_DRAW || step == Step.PATTERN_CONFIRM

    fun start(
        appLabel: String,
        explicitKind: VaultLockKind? = null,
    ): String {
        this.appLabel = appLabel.trim()
        kind = VaultCommands.kindFor(this.appLabel!!, explicitKind)
        username = ""
        password = ""
        pin = ""
        unlockMethod = null
        patternCapture.reset()
        return if (kind == VaultLockKind.WEB) {
            step = Step.IDENTIFIER
            "${this.appLabel} ka username, email ya number " +
                "likhen. Kisi ko nazar nahi ayega. Band karna " +
                "ho to 'cancel' likhen."
        } else {
            step = Step.UNLOCK_CHOICE
            "${this.appLabel} ka lock kaisa hai? 'pattern', " +
                "'password' ya 'pin' likhen. Band karna ho to " +
                "'cancel' likhen."
        }
    }

    fun cancel() {
        appLabel = null
        kind = null
        step = null
        username = ""
        password = ""
        pin = ""
        unlockMethod = null
        patternCapture.reset()
    }

    sealed interface Outcome {
        /** Ask the user this next question. */
        data class Prompt(val text: String) : Outcome

        /** Flow finished; store this secret now, then forget it. */
        data class Complete(
            val appLabel: String,
            val kind: VaultLockKind,
            val unlockMethod: VaultUnlockMethod?,
            val secret: VaultSecret,
            val biometricBound: Boolean,
        ) : Outcome

        data object Cancelled : Outcome
    }

    /**
     * Drawn pattern from the grid UI. First draw asks for the
     * confirm draw; mismatch restarts capture, nothing stored.
     */
    fun onPatternDrawn(sequence: List<Int>): Outcome? {
        val current = step ?: return null
        if (current != Step.PATTERN_DRAW &&
            current != Step.PATTERN_CONFIRM
        ) {
            return null
        }
        return when (val result = patternCapture.onDrawn(sequence)) {
            PatternCapture.Result.Invalid -> Outcome.Prompt(
                "Pattern 4 se 9 dots ka ho, har dot ek baar. " +
                    "Dobara banayen.",
            )
            PatternCapture.Result.NeedConfirm -> {
                step = Step.PATTERN_CONFIRM
                Outcome.Prompt("Wahi pattern dobara banayen.")
            }
            PatternCapture.Result.Mismatch -> {
                step = Step.PATTERN_DRAW
                Outcome.Prompt(
                    "Pattern match nahi hua. Dobara banayen.",
                )
            }
            is PatternCapture.Result.Confirmed -> {
                step = Step.FINGERPRINT_OPT_IN
                Outcome.Prompt(
                    "Pattern ke liye fingerprint lazmi hai: ek " +
                        "baar ungli se vault khulega, phir pattern " +
                        "mein khud lagaoon ga. 'haan' likhen.",
                )
            }
        }
    }

    /** Feed one user message; null when no flow is active. */
    fun onMessage(raw: String): Outcome? {
        val current = step ?: return null
        val text = raw.trim()
        if (text.equals("cancel", ignoreCase = true) ||
            text == "بند" || text.equals("band", ignoreCase = true)
        ) {
            cancel()
            return Outcome.Cancelled
        }
        return when (current) {
            Step.IDENTIFIER -> {
                if (text.isEmpty()) {
                    Outcome.Prompt("Khali hai, dobara likhen.")
                } else {
                    username = text
                    step = Step.PASSWORD
                    Outcome.Prompt(
                        "Ab password likhen. Screen par nazar " +
                            "nahi ayega, chat mein save bhi nahi.",
                    )
                }
            }
            Step.UNLOCK_CHOICE -> when (text.lowercase()) {
                "pattern", "پیٹرن" -> {
                    unlockMethod = VaultUnlockMethod.PATTERN
                    step = Step.PATTERN_DRAW
                    Outcome.Prompt("Pattern banayen.")
                }
                "password", "پاس ورڈ" -> {
                    unlockMethod = VaultUnlockMethod.PASSWORD
                    step = Step.PASSWORD
                    Outcome.Prompt(
                        "App ka password likhen. Screen par " +
                            "nazar nahi ayega.",
                    )
                }
                "pin", "پن" -> {
                    unlockMethod = VaultUnlockMethod.PIN
                    step = Step.APP_PIN
                    Outcome.Prompt("App ka PIN likhen.")
                }
                else -> Outcome.Prompt(
                    "'pattern', 'password' ya 'pin' likhen.",
                )
            }
            Step.PASSWORD -> {
                if (text.isEmpty()) {
                    Outcome.Prompt("Password khali hai, dobara likhen.")
                } else {
                    password = text
                    if (kind == VaultLockKind.WEB) {
                        step = Step.APP_PIN
                        Outcome.Prompt(
                            "PIN hai to likhen, nahi to 'nahi'.",
                        )
                    } else {
                        step = Step.FINGERPRINT_OPT_IN
                        fingerprintPrompt()
                    }
                }
            }
            Step.APP_PIN -> {
                if (kind == VaultLockKind.WEB) {
                    pin = if (text.lowercase() in SKIP_WORDS ||
                        text == "نہیں"
                    ) {
                        ""
                    } else {
                        text
                    }
                } else {
                    if (text.isEmpty() ||
                        text.lowercase() in SKIP_WORDS
                    ) {
                        return Outcome.Prompt("PIN likhen.")
                    }
                    pin = text
                }
                step = Step.FINGERPRINT_OPT_IN
                fingerprintPrompt()
            }
            Step.PATTERN_DRAW, Step.PATTERN_CONFIRM -> {
                // Masked typed fallback for the draw grid.
                val sequence = PatternBrain.parseSequence(text)
                    ?: return Outcome.Prompt(
                        "Grid par pattern banayen, ya dots ke " +
                            "number likhen jaise 1-2-5-8.",
                    )
                onPatternDrawn(sequence)
                    ?: Outcome.Prompt("Pattern banayen.")
            }
            Step.FINGERPRINT_OPT_IN -> {
                val pattern = patternCapture.confirmedSequence
                    ?.let { PatternBrain.formatSequence(it) } ?: ""
                // Pattern entries are always fingerprint-bound.
                val yes = pattern.isNotEmpty() ||
                    text.lowercase() in YES_WORDS || text == "ہاں"
                val label = appLabel.orEmpty()
                val entryKind = kind ?: VaultLockKind.APP
                val method = unlockMethod
                val secret = VaultSecret(
                    username, password, pin = pin, pattern = pattern,
                )
                cancel()
                Outcome.Complete(
                    label, entryKind, method, secret,
                    biometricBound = yes,
                )
            }
        }
    }

    private fun fingerprintPrompt(): Outcome.Prompt =
        Outcome.Prompt(
            "Fingerprint lock lagaoon? 'haan' ya 'nahi' likhen.",
        )

    private companion object {
        val SKIP_WORDS = setOf("nahi", "nahin", "no", "skip", "-")
        val YES_WORDS = setOf(
            "haan", "han", "yes", "y", "ji", "theek", "lagao", "ok",
        )
    }
}

/**
 * Drawn-pattern capture: draw once, draw again to confirm.
 * Pure logic, tested. Sequence never leaves this object except
 * as the confirmed value handed to the encrypted store.
 */
class PatternCapture {

    sealed interface Result {
        data object Invalid : Result
        data object NeedConfirm : Result
        data object Mismatch : Result
        data class Confirmed(val sequence: List<Int>) : Result
    }

    private var firstDraw: List<Int>? = null

    var confirmedSequence: List<Int>? = null
        private set

    fun reset() {
        firstDraw = null
        confirmedSequence = null
    }

    fun onDrawn(sequence: List<Int>): Result {
        if (!isValid(sequence)) return Result.Invalid
        val first = firstDraw
        return if (first == null) {
            firstDraw = sequence
            Result.NeedConfirm
        } else if (first == sequence) {
            confirmedSequence = sequence
            Result.Confirmed(sequence)
        } else {
            firstDraw = null
            Result.Mismatch
        }
    }

    companion object {
        /** 4-9 dots, each 1..9, no repeat (Android rule). */
        fun isValid(sequence: List<Int>): Boolean =
            sequence.size in PatternBrain.MIN_DOTS..
                PatternBrain.GRID_DOTS &&
                sequence.all { it in 1..PatternBrain.GRID_DOTS } &&
                sequence.toSet().size == sequence.size
    }
}
