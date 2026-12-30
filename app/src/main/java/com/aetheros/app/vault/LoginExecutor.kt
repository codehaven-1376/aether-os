package com.aetheros.app.vault

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.aetheros.app.AuditLog
import com.aetheros.app.brain.FieldDescriptor
import com.aetheros.common.PinAlternative
import com.aetheros.common.ProtectedZones
import com.aetheros.reflex.AetherAccessibilityService
import com.aetheros.reflex.NodeIdentity
import com.aetheros.reflex.UiNodeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * SecureVault + LoginBrain executor: chat commands, secure entry,
 * login fill, pause/resume. Replies are short Roman Urdu and never
 * contain a secret value. Audit records kinds/states only.
 *
 * Flow: `vault add <app>` collects username/password/fingerprint
 * opt-in through the masked secure-entry flow. `vault login <app>`
 * (explicit user command) opens the app, LoginBrain decides what
 * the screen needs, vault fills by identity, captcha/fingerprint
 * lock pause for the user and resume automatically, OTP is asked
 * once and never stored. A fingerprint lock offering a typed
 * PIN/password alternative takes that route instead (identity
 * tap + vault fill), so the user is not disturbed for their
 * finger; pattern-only options still pause for the finger.
 * Session persistence is the app's own
 * (cookies/token stay in that app); trusted-device / passkey
 * prompts inside the app are the user's to accept once, after
 * which logins usually stop asking.
 */
class LoginExecutor(
    private val uiContext: Context,
    private val openApp: (String) -> String,
) {
    private val appContext: Context = uiContext.applicationContext
    private val store = SecureVaultStore(appContext)
    private val entryFlow = VaultEntryFlow()

    private var session: LoginSession? = null
    private var sessionAppLabel: String? = null
    private var pausePollJob: Job? = null
    private var pendingResumeReply: String? = null

    val secureEntryActive: Boolean get() = entryFlow.active
    val maskInput: Boolean get() = entryFlow.maskInput

    /** True while chat UI must show the 3x3 pattern draw grid. */
    val patternCaptureActive: Boolean
        get() = entryFlow.patternCaptureActive

    /** Drawn pattern from grid UI; reply text, never the value. */
    suspend fun onPatternDrawn(sequence: List<Int>): String? =
        when (val outcome = entryFlow.onPatternDrawn(sequence)) {
            is VaultEntryFlow.Outcome.Prompt -> outcome.text
            is VaultEntryFlow.Outcome.Complete ->
                completeEntry(outcome)
            VaultEntryFlow.Outcome.Cancelled ->
                "Vault add band kar diya."
            null -> null
        }
    val waitingOtp: Boolean
        get() = session?.state == LoginSession.State.WAITING_OTP

    /**
     * Intercept a chat line when it belongs to vault/login.
     * Null = not ours, ordinary routing continues. [fromVoice]
     * secrets are never accepted by voice.
     */
    suspend fun intercept(text: String, fromVoice: Boolean): String? {
        if (entryFlow.active) {
            if (fromVoice) {
                return "Vault ki maloomat awaz se nahi, likh kar den."
            }
            return onEntryMessage(text)
        }
        if (waitingOtp) {
            val code = LoginBrain.normaliseOtp(text)
            if (code != null && !fromVoice) return fillOtp(code)
            if (fromVoice) return "Code likh kar den, awaz se nahi."
        }
        val command = VaultCommands.parse(text) ?: return null
        if (fromVoice && command is VaultCommand.Add) {
            return "Vault mein likh kar add karen, awaz se nahi."
        }
        return when (command) {
            is VaultCommand.Add -> {
                // WEB lock needs a real URL/domain identity.
                if (command.kind == VaultLockKind.WEB &&
                    !VaultDomain.isDomainLike(command.app)
                ) {
                    "Website ka URL likhen, jaise " +
                        "'vault add web example.com'."
                } else {
                    entryFlow.start(command.app, command.kind)
                }
            }
            VaultCommand.List -> listEntries()
            is VaultCommand.Delete ->
                deleteEntry(command.app, command.kind)
            is VaultCommand.Login ->
                login(command.app, command.kind)
        }
    }

    /**
     * Deliver a background auto-resume reply once. The pause poll
     * does the resuming itself; this never hijacks an unrelated
     * command to force a resume check.
     */
    fun resumeIfUnblocked(): String? {
        val reply = pendingResumeReply
        pendingResumeReply = null
        return reply
    }

    /**
     * Enter a pause and watch for the wall to disappear: captcha
     * solved or fingerprint unlocked by the user, then resume
     * automatically (bounded 5-minute watch, 2s checks). The
     * resume reply is delivered on the next chat line.
     */
    private fun pause(
        current: LoginSession,
        decision: LoginDecision,
    ): String? {
        val message = current.pauseFor(decision)
        if (current.paused && !waitingOtp) {
            pausePollJob?.cancel()
            pausePollJob = CoroutineScope(Dispatchers.Main).launch {
                repeat(150) {
                    delay(2000)
                    val label = sessionAppLabel ?: return@launch
                    if (session !== current || !current.paused) {
                        return@launch
                    }
                    val state = currentScreenState() ?: return@launch
                    if (current.onScreenObserved(state)) {
                        AuditLog.record(
                            appContext,
                            "vault login auto-resumed app=$label",
                        )
                        pendingResumeReply = continueLogin(label)
                        return@launch
                    }
                }
            }
        }
        return message
    }

    private suspend fun onEntryMessage(text: String): String =
        when (val outcome = entryFlow.onMessage(text)) {
            is VaultEntryFlow.Outcome.Prompt -> outcome.text
            VaultEntryFlow.Outcome.Cancelled -> "Vault add band kar diya."
            is VaultEntryFlow.Outcome.Complete ->
                completeEntry(outcome)
            null -> "Samajh nahi aya."
        }

    private suspend fun completeEntry(
        outcome: VaultEntryFlow.Outcome.Complete,
    ): String {
        if (outcome.biometricBound) {
            val ok = VaultBiometricGate.authenticate(
                uiContext,
                title = "Fingerprint lock",
                subtitle = "${outcome.appLabel} vault",
            )
            if (!ok) {
                return "Fingerprint nahi laga, kuch save nahi " +
                    "hua. Dobara 'vault add ${outcome.appLabel}' " +
                    "likhen."
            }
        }
        // WEB lock: identity is the normalised domain, never a
        // package. APP lock: only the app name, package binds
        // on first login sighting.
        val domain = if (outcome.kind == VaultLockKind.WEB) {
            VaultDomain.normalize(outcome.appLabel)
        } else {
            null
        }
        if (outcome.kind == VaultLockKind.WEB && domain == null) {
            return "Website ka URL theek nahi, kuch save nahi hua."
        }
        val savedLabel = domain ?: outcome.appLabel
        val saved = store.save(
            appLabel = savedLabel,
            packageName = null,
            secret = outcome.secret,
            domain = domain,
            biometricBound = outcome.biometricBound,
            kind = outcome.kind,
            unlockMethod = outcome.unlockMethod,
        )
        outcome.secret.clear()
        return if (saved) {
            AuditLog.record(
                appContext,
                "vault entry saved kind=${outcome.kind} " +
                    "app=$savedLabel " +
                    "fingerprint=${outcome.biometricBound}",
            )
            "$savedLabel vault mein save ho gaya. " +
                "Login ke liye 'vault login $savedLabel' likhen."
        } else {
            "Save nahi ho saka. Dobara koshish karen."
        }
    }

    private fun listEntries(): String {
        val entries = store.listMeta()
        if (entries.isEmpty()) {
            return "Vault khali hai. 'vault add <app>' likhen."
        }
        return "Vault mein hai: " +
            entries.joinToString(", ") { it.listLine() }
    }

    private fun deleteEntry(
        app: String,
        kind: VaultLockKind? = null,
    ): String =
        if (store.delete(app, kind)) {
            AuditLog.record(appContext, "vault entry deleted app=$app")
            "$app vault se hata diya."
        } else {
            "$app vault mein nahi mila."
        }

    private suspend fun login(
        appLabel: String,
        kind: VaultLockKind? = null,
    ): String {
        val meta = store.metaFor(appLabel, kind)
            ?: return "$appLabel vault mein nahi hai. " +
                "Pehle 'vault add $appLabel' likhen."
        session = LoginSession(appLabel)
        sessionAppLabel = appLabel
        val domain = if (meta.lockKind == VaultLockKind.WEB) meta.domain else null
        if (domain != null) {
            if (!openWebsite(domain)) {
                return "$domain browser mein khul nahi saka."
            }
            // Browser + page load settle longer than an app.
            delay(3000)
        } else {
            openApp(appLabel)
            delay(1200)
        }
        return continueLogin(appLabel, meta)
    }

    private suspend fun continueLogin(
        appLabel: String,
        knownMeta: VaultEntryMeta? = null,
        pinAlternativeTried: Boolean = false,
        patternTried: Boolean = false,
        patternOpenTried: Boolean = false,
    ): String {
        val meta = knownMeta ?: store.metaFor(appLabel)
            ?: return "$appLabel vault mein nahi hai."
        val current = session ?: LoginSession(appLabel).also {
            session = it
            sessionAppLabel = appLabel
        }
        // Wait briefly for the app screen to settle.
        var snapshot = AetherAccessibilityService.currentSnapshot()
        var waited = 0
        while ((snapshot == null ||
                (meta.packageName != null &&
                    snapshot.packageName != meta.packageName)) &&
            waited < 6
        ) {
            delay(700)
            snapshot = AetherAccessibilityService.currentSnapshot()
            waited++
        }
        snapshot ?: return "Accessibility band hai, pehle on karen."
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            current.fail("protected")
            return "Ye protected app hai, yahan login nahi bhar sakta."
        }
        // First successful sighting binds an app entry to this
        // package; from then on the package-match guard is exact.
        // Website entries never bind to a browser package: the
        // visible domain is their identity (anti-phishing).
        if (meta.lockKind == VaultLockKind.APP &&
            meta.packageName == null) {
            store.bindPackage(appLabel, snapshot.packageName)
        }
        val boundMeta = store.metaFor(appLabel) ?: meta
        val pairs = fieldPairs(snapshot.root)
        val texts = visibleTexts(snapshot.root)
        val patternDots = if (boundMeta.lockKind == VaultLockKind.APP) {
            PatternBrain.detectDots(
                snapshot.root?.flatten().orEmpty(),
            )
        } else {
            emptyList()
        }
        val decision = if (boundMeta.lockKind == VaultLockKind.WEB) {
            LoginBrain.decideWeb(
                browserPackage = snapshot.packageName,
                fields = pairs.map { it.first },
                visibleTexts = texts,
                entry = boundMeta,
            )
        } else {
            LoginBrain.decide(
                packageName = snapshot.packageName,
                fields = pairs.map { it.first },
                visibleTexts = texts,
                entry = boundMeta,
                patternDots = patternDots,
            )
        }
        AuditLog.record(
            appContext,
            "vault login decision=${decision::class.simpleName} " +
                "app=$appLabel",
        )
        return when (decision) {
            is LoginDecision.Fill -> fillAndSubmit(
                appLabel, boundMeta, snapshot.packageName, pairs,
                decision, pinAlternativeTried,
            )
            is LoginDecision.UsePinAlternative ->
                usePinAlternative(
                    appLabel, boundMeta, snapshot, pairs, decision,
                    pinAlternativeTried, current,
                )
            is LoginDecision.UsePatternAlternative ->
                usePatternAlternative(
                    appLabel, boundMeta, snapshot, patternDots,
                    decision, patternTried, patternOpenTried,
                    current,
                )
            LoginDecision.AskOtp,
            LoginDecision.PauseForCaptcha,
            LoginDecision.PauseForFingerprint,
            -> pause(current, decision)
                ?: "Intezar kar raha hoon."
            LoginDecision.NoVaultEntry ->
                "$appLabel vault mein nahi hai. " +
                    "'vault add $appLabel' likhen."
            is LoginDecision.Refuse -> {
                current.fail(decision.reason)
                decision.reason
            }
            LoginDecision.NoLoginScreen -> {
                current.done()
                "Login screen nazar nahi ayi, shayad pehle se " +
                    "login hai."
            }
        }
    }

    private suspend fun fillAndSubmit(
        appLabel: String,
        meta: VaultEntryMeta,
        packageName: String,
        pairs: List<Pair<FieldDescriptor, UiNodeSnapshot>>,
        decision: LoginDecision.Fill,
        pinAlternativeTried: Boolean = false,
    ): String {
        if (decision.needsBiometricGate) {
            val ok = VaultBiometricGate.authenticate(
                uiContext,
                title = "Fingerprint",
                subtitle = "$appLabel login",
            )
            if (!ok) return "Fingerprint nahi laga, login ruk gaya."
        }
        val secret = store.secretFor(appLabel)
            ?: return "Vault khul nahi saka. Fingerprint dobara " +
                "lagana pare to 'vault login $appLabel' phir likhen."
        session?.startFilling()
        var filled = 0
        decision.usernameField?.let { field ->
            val node = pairs.firstOrNull { it.first === field.descriptor }
                ?.second
            if (node != null && AetherAccessibilityService
                    .performVaultSetText(
                        NodeIdentity.fromSnapshot(node),
                        expectedPackage = packageName,
                        expectPassword = false,
                        value = secret.username,
                    )
            ) {
                filled++
            }
        }
        decision.passwordField?.let { field ->
            val node = pairs.firstOrNull { it.first === field.descriptor }
                ?.second
            if (node != null && AetherAccessibilityService
                    .performVaultSetText(
                        NodeIdentity.fromSnapshot(node),
                        expectedPackage = packageName,
                        expectPassword = true,
                        value = secret.password,
                    )
            ) {
                filled++
            }
        }
        decision.pinField?.let { field ->
            val node = pairs.firstOrNull { it.first === field.descriptor }
                ?.second
            // Vault PIN when saved, else the vault password (user
            // may have saved the app PIN as the password).
            val value = secret.pin.ifEmpty { secret.password }
            if (node != null && AetherAccessibilityService
                    .performVaultSetText(
                        NodeIdentity.fromSnapshot(node),
                        expectedPackage = packageName,
                        expectPassword = node.password,
                        value = value,
                    )
            ) {
                filled++
            }
        }
        secret.clear()
        if (filled == 0) {
            session?.fail("fill failed")
            return "Field bhar nahi saka, screen badal gayi hogi."
        }
        AuditLog.record(
            appContext,
            "vault login filled fields=$filled app=$appLabel",
        )
        delay(400)
        tapLoginButton()
        delay(1500)
        // What does the screen need next? OTP/captcha/finger pause
        // with one message; anything else means we are through.
        val nextState = currentScreenState()
        val current = session
        if (current != null && nextState != null) {
            val pauseDecision = when (nextState) {
                LoginScreenState.OTP_CHALLENGE -> LoginDecision.AskOtp
                LoginScreenState.CAPTCHA_CHALLENGE ->
                    LoginDecision.PauseForCaptcha
                LoginScreenState.BIOMETRIC_LOCK ->
                    LoginDecision.PauseForFingerprint
                else -> null
            }
            if (pauseDecision == LoginDecision.PauseForFingerprint &&
                !pinAlternativeTried && pinAlternativeOnScreen()
            ) {
                return continueLogin(
                    appLabel, pinAlternativeTried = true,
                )
            }
            if (pauseDecision != null) {
                return pause(current, pauseDecision)
                    ?: "Intezar kar raha hoon."
            }
        }
        current?.done()
        return "$appLabel login bhar diya. Aage code ya captcha " +
            "aye to mein ruk kar bata doon ga."
    }

    /**
     * Typed PIN/password alternative route: tap the app's own
     * alternative button by identity, then re-decide (PIN field
     * open -> Fill). One attempt only; failure falls back to
     * pausing for the user's finger, never a pattern, never a
     * coordinate, never the device lock screen.
     */
    private suspend fun usePinAlternative(
        appLabel: String,
        meta: VaultEntryMeta,
        snapshot: com.aetheros.reflex.ScreenSnapshot,
        pairs: List<Pair<FieldDescriptor, UiNodeSnapshot>>,
        decision: LoginDecision.UsePinAlternative,
        pinAlternativeTried: Boolean,
        current: LoginSession,
    ): String {
        if (decision.pinField != null) {
            return fillAndSubmit(
                appLabel, meta, snapshot.packageName, pairs,
                LoginDecision.Fill(
                    usernameField = null,
                    passwordField = null,
                    needsBiometricGate = decision.needsBiometricGate,
                    pinField = decision.pinField,
                ),
                pinAlternativeTried = true,
            )
        }
        if (pinAlternativeTried) {
            return pause(current, LoginDecision.PauseForFingerprint)
                ?: "Intezar kar raha hoon."
        }
        val node = snapshot.root?.flatten()
            ?.filter { it.visible && it.clickable }
            ?.firstOrNull {
                PinAlternative.isAlternativeLabel(
                    it.text ?: it.contentDescription,
                )
            }
        val tapped = node != null &&
            AetherAccessibilityService.performVaultAlternativeClick(
                NodeIdentity.fromSnapshot(node),
                expectedPackage = snapshot.packageName,
            )
        if (!tapped) {
            return pause(current, LoginDecision.PauseForFingerprint)
                ?: "Intezar kar raha hoon."
        }
        AuditLog.record(
            appContext,
            "vault login pin-alternative opened app=$appLabel",
        )
        delay(900)
        return continueLogin(appLabel, pinAlternativeTried = true)
    }

    /**
     * Pattern route, identity way (owner order: invent it).
     * Finger once authorises the fingerprint-bound vault entry,
     * then the stored dot sequence is connected dot by dot via
     * each dot's own accessibility focus/action — one attempt
     * per command, verified by unlock delta, failure stops
     * (no retry loop, no lockout risk). Dots with no identity
     * actions, device lock screen and protected packages are
     * refused by PatternBrain verdict before anything runs;
     * fallback is PIN/password alternative or the user's
     * finger. No coordinates, no gesture drawing, ever.
     */
    private suspend fun usePatternAlternative(
        appLabel: String,
        meta: VaultEntryMeta,
        snapshot: com.aetheros.reflex.ScreenSnapshot,
        dots: List<PatternDot>,
        decision: LoginDecision.UsePatternAlternative,
        patternTried: Boolean,
        patternOpenTried: Boolean,
        current: LoginSession,
    ): String {
        if (patternTried) {
            return pause(current, LoginDecision.PauseForFingerprint)
                ?: "Intezar kar raha hoon."
        }
        if (dots.isEmpty()) {
            if (patternOpenTried) {
                return pause(
                    current, LoginDecision.PauseForFingerprint,
                ) ?: "Intezar kar raha hoon."
            }
            // Grid not open yet: tap the app's own pattern
            // button by identity, then re-decide once.
            val node = snapshot.root?.flatten()
                ?.filter { it.visible && it.clickable }
                ?.firstOrNull {
                    PatternBrain.isPatternLabel(
                        it.text ?: it.contentDescription,
                    )
                }
            val tapped = node != null &&
                AetherAccessibilityService
                    .performVaultPatternAlternativeClick(
                        NodeIdentity.fromSnapshot(node),
                        expectedPackage = snapshot.packageName,
                    )
            if (!tapped) {
                return pause(
                    current, LoginDecision.PauseForFingerprint,
                ) ?: "Intezar kar raha hoon."
            }
            delay(900)
            return continueLogin(
                appLabel, patternOpenTried = true,
            )
        }
        // Finger once: pattern entries are fingerprint-bound.
        val ok = VaultBiometricGate.authenticate(
            uiContext,
            title = "Fingerprint",
            subtitle = "$appLabel pattern",
        )
        if (!ok) return "Fingerprint nahi laga, pattern ruk gaya."
        val secret = store.secretFor(appLabel)
            ?: return "Vault khul nahi saka."
        val sequence = PatternBrain.parseSequence(secret.pattern)
        val verdict = PatternBrain.verdict(
            packageName = snapshot.packageName,
            entry = meta,
            hasStoredPattern = secret.pattern.isNotEmpty(),
            dots = dots,
            sequence = sequence,
        )
        if (verdict is PatternBrain.PatternVerdict.Refused) {
            secret.clear()
            AuditLog.record(
                appContext,
                "vault pattern refused app=$appLabel",
            )
            return verdict.reason + " Ungli laga dein, mein " +
                "intezar kar raha hoon."
        }
        val mapped = PatternBrain.mapSequence(sequence!!, dots)
            ?: run {
                secret.clear()
                return "Pattern dots pehchan se nahi mile. " +
                    "Ungli laga dein."
            }
        secret.clear()
        session?.startFilling()
        // ONE attempt: connect each dot by identity, in order.
        for (dot in mapped) {
            val connected = AetherAccessibilityService
                .performVaultPatternDot(
                    NodeIdentity.fromSnapshot(dot.node),
                    expectedPackage = snapshot.packageName,
                )
            if (!connected) {
                session?.fail("pattern dot failed")
                AuditLog.record(
                    appContext,
                    "vault pattern attempt stopped app=$appLabel",
                )
                return "Pattern beech mein ruk gaya, dobara " +
                    "koshish nahi karoon ga taake app lock na " +
                    "ho. Ungli laga dein ya khud pattern bana " +
                    "dein."
            }
            delay(180)
        }
        delay(1200)
        val nextState = currentScreenState()
        AuditLog.record(
            appContext,
            "vault pattern attempted app=$appLabel " +
                "unlocked=${nextState != LoginScreenState.BIOMETRIC_LOCK && nextState != LoginScreenState.PATTERN_LOCK}",
        )
        if (nextState == LoginScreenState.BIOMETRIC_LOCK ||
            nextState == LoginScreenState.PATTERN_LOCK
        ) {
            // Wrong pattern or still locked: stop, never retry.
            return pause(current, LoginDecision.PauseForFingerprint)
                ?.plus(
                    " Pattern nahi khula, dobara koshish nahi " +
                        "karoon ga.",
                ) ?: "Pattern nahi khula."
        }
        current.done()
        return "$appLabel pattern se khul gaya, aap ko " +
            "disturb nahi kiya."
    }

    private fun pinAlternativeOnScreen(): Boolean {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return false
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return false
        }
        return PinAlternative.findLabel(
            visibleTexts(snapshot.root),
        ) != null
    }

    private suspend fun fillOtp(code: String): String {
        val label = sessionAppLabel ?: return "Koi login chal nahi raha."
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return "Accessibility band hai, pehle on karen."
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return "Ye protected app hai, code nahi bhar sakta."
        }
        // Website session: domain must still match before the
        // one-time code goes anywhere.
        val webDomain = store.metaFor(label)?.domain
        if (webDomain != null) {
            val first = VaultDomain.extractVisible(
                visibleTexts(snapshot.root),
            ).firstOrNull()
            if (first == null ||
                !VaultDomain.matches(webDomain, first)
            ) {
                return "Domain ki tasdeeq nahi hui, code nahi " +
                    "bharoon ga. Sahi website khol kar dobara kahen."
            }
        }
        val pairs = fieldPairs(snapshot.root)
        val otpPair = pairs.firstOrNull {
            LoginBrain.kindOf(it.first) == LoginFieldKind.OTP
        } ?: pairs.firstOrNull { it.first.editable }
            ?: return "Code wala field nahi mila."
        val done = AetherAccessibilityService.performVaultSetText(
            NodeIdentity.fromSnapshot(otpPair.second),
            expectedPackage = snapshot.packageName,
            expectPassword = otpPair.second.password,
            value = code,
        )
        // Code used once, never stored, never audited.
        if (!done) return "Code bhar nahi saka."
        session?.onScreenObserved(LoginScreenState.LOGIN_FORM)
        delay(400)
        tapLoginButton()
        delay(1200)
        val nextState = currentScreenState()
        val current = session
        if (current != null &&
            nextState == LoginScreenState.CAPTCHA_CHALLENGE
        ) {
            return pause(current, LoginDecision.PauseForCaptcha)
                ?: "Intezar kar raha hoon."
        }
        if (current != null &&
            nextState == LoginScreenState.BIOMETRIC_LOCK
        ) {
            if (pinAlternativeOnScreen()) {
                return continueLogin(label, pinAlternativeTried = true)
            }
            return pause(current, LoginDecision.PauseForFingerprint)
                ?: "Intezar kar raha hoon."
        }
        current?.done()
        AuditLog.record(appContext, "vault login otp filled app=$label")
        return "Code bhar diya, $label login aage barh gaya."
    }

    /** Open a vault website in the default browser (https only). */
    private fun openWebsite(domain: String): Boolean = try {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://$domain"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
        true
    } catch (e: Exception) {
        false
    }

    /** Tap the login/sign-in/continue button by identity. */
    private fun tapLoginButton(): Boolean {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return false
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return false
        }
        val words = listOf(
            "login", "log in", "sign in", "continue", "next",
            "verify", "submit", "لاگ ان", "آگے",
        )
        val node = snapshot.root?.flatten()
            ?.filter { it.visible && it.clickable }
            ?.firstOrNull { candidate ->
                val label = (candidate.text ?: candidate.contentDescription)
                    ?.lowercase() ?: return@firstOrNull false
                words.any { label == it || label.contains(it) } &&
                    !ProtectedZones.isProtectedText(label)
            } ?: return false
        return AetherAccessibilityService.performIdentityClick(
            NodeIdentity.fromSnapshot(node),
        ) != null
    }

    private fun currentScreenState(): LoginScreenState? {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return null
        val pairs = fieldPairs(snapshot.root)
        return LoginBrain.screenState(
            packageName = snapshot.packageName,
            fields = pairs.map { it.first },
            visibleTexts = visibleTexts(snapshot.root),
            hasPatternGrid = PatternBrain.detectDots(
                snapshot.root?.flatten().orEmpty(),
            ).isNotEmpty(),
        )
    }

    private fun fieldPairs(
        root: UiNodeSnapshot?,
    ): List<Pair<FieldDescriptor, UiNodeSnapshot>> =
        root?.flatten()
            ?.filter { it.visible && it.editable }
            ?.map { node ->
                FieldDescriptor(
                    label = node.text ?: node.contentDescription,
                    hint = node.hintText,
                    viewId = node.viewId,
                    className = node.className,
                    inputType = node.inputType,
                    isPassword = node.password,
                    editable = true,
                    // Password content is never read.
                    currentText = if (node.password) null else node.text,
                ) to node
            }
            .orEmpty()

    private fun visibleTexts(root: UiNodeSnapshot?): List<String> =
        root?.flatten()
            ?.filter { it.visible && !it.password }
            ?.flatMap { listOfNotNull(it.text, it.contentDescription) }
            .orEmpty()
}
