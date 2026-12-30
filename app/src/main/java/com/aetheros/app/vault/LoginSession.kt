package com.aetheros.app.vault

/**
 * Login pause/resume state machine (pure, tested).
 *
 * Fingerprint-lock respect (owner order): an app with fingerprint
 * lock must not be disturbed — the agent pauses, tells the user
 * once to unlock with their finger, waits, and resumes by itself
 * when the unlocked screen appears. Same shape for captcha: user
 * solves it themselves, agent resumes after. Android biometric
 * only ever returns success/failure to apps; no fingerprint data
 * is captured, stored or needed here — the unlock happens inside
 * the other app / system prompt, we only observe the screen state
 * change afterwards.
 */
class LoginSession(val appLabel: String) {

    enum class State {
        IDLE, FILLING, WAITING_OTP, WAITING_CAPTCHA,
        WAITING_FINGERPRINT, RESUMING, DONE, FAILED,
    }

    var state: State = State.IDLE
        private set

    /** User told once per pause; never nagged. */
    var toldUser: Boolean = false
        private set

    var failureReason: String? = null
        private set

    val paused: Boolean
        get() = state == State.WAITING_OTP ||
            state == State.WAITING_CAPTCHA ||
            state == State.WAITING_FINGERPRINT

    val finished: Boolean
        get() = state == State.DONE || state == State.FAILED

    fun startFilling() {
        if (state == State.IDLE || state == State.RESUMING) {
            state = State.FILLING
            toldUser = false
        }
    }

    /**
     * Enter a pause. Returns the one-time message for the user, or
     * null when already paused for the same reason (tell once).
     */
    fun pauseFor(decision: LoginDecision): String? {
        val next = when (decision) {
            LoginDecision.AskOtp -> State.WAITING_OTP
            LoginDecision.PauseForCaptcha -> State.WAITING_CAPTCHA
            LoginDecision.PauseForFingerprint -> State.WAITING_FINGERPRINT
            else -> return null
        }
        if (state == next && toldUser) return null
        state = next
        toldUser = true
        return when (next) {
            State.WAITING_OTP ->
                "Code manga hai. Jo code aya hai woh yahan likhen, " +
                    "ek dafa istemal kar ke bhool jaoon ga."
            State.WAITING_CAPTCHA ->
                "Captcha aya hai, ye aap khud hal karen. Ho jaye to " +
                    "mein wahi se aage barh jaoon ga."
            State.WAITING_FINGERPRINT ->
                "Is app par fingerprint lock hai. Aap ungli laga " +
                    "kar khol den, mein intezar kar raha hoon, " +
                    "khulte hi wahi se aage barh jaoon ga."
            else -> null
        }
    }

    /**
     * Observe the screen while paused. When the challenge state is
     * gone, resume automatically. Returns true on resume.
     */
    fun onScreenObserved(stateNow: LoginScreenState): Boolean {
        if (!paused) return false
        val stillBlocked = when (state) {
            State.WAITING_CAPTCHA ->
                stateNow == LoginScreenState.CAPTCHA_CHALLENGE
            State.WAITING_FINGERPRINT ->
                stateNow == LoginScreenState.BIOMETRIC_LOCK ||
                    stateNow == LoginScreenState.PATTERN_LOCK
            State.WAITING_OTP ->
                stateNow == LoginScreenState.OTP_CHALLENGE
            else -> false
        }
        if (stillBlocked) return false
        state = State.RESUMING
        toldUser = false
        return true
    }

    fun done() {
        state = State.DONE
    }

    fun fail(reason: String) {
        state = State.FAILED
        failureReason = reason
    }
}
