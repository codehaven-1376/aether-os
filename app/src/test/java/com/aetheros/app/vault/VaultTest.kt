package com.aetheros.app.vault

import com.aetheros.app.brain.FieldDescriptor
import com.aetheros.common.PinAlternative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultTest {

    private fun field(
        label: String? = null,
        hint: String? = null,
        viewId: String? = null,
        isPassword: Boolean = false,
    ) = FieldDescriptor(
        label = label,
        hint = hint,
        viewId = viewId,
        className = "android.widget.EditText",
        isPassword = isPassword,
    )

    private fun meta(
        pkg: String? = "com.example.app",
        biometric: Boolean = false,
    ) = VaultEntryMeta(
        appKey = "example",
        label = "Example",
        packageName = pkg,
        biometricBound = biometric,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    // ---- command parsing + redaction ----

    @Test
    fun vaultCommandsParse() {
        assertEquals(
            VaultCommand.Add("gmail"),
            VaultCommands.parse("vault add gmail"),
        )
        assertEquals(VaultCommand.List, VaultCommands.parse("vault list"))
        assertEquals(
            VaultCommand.Delete("gmail"),
            VaultCommands.parse("vault delete gmail"),
        )
        assertEquals(
            VaultCommand.Login("gmail"),
            VaultCommands.parse("vault login gmail"),
        )
        assertNull(VaultCommands.parse("whatsapp kholo"))
        assertEquals("my-app", VaultCommands.appKey(" My  App "))
    }

    @Test
    fun secretsNeverReachStorageText() {
        assertTrue(VaultRedaction.mustRedact("vault add gmail", false))
        assertTrue(VaultRedaction.mustRedact("hunter2", true))
        assertFalse(VaultRedaction.mustRedact("whatsapp kholo", false))
        assertEquals(
            VaultRedaction.MASK,
            VaultRedaction.redact("hunter2", secureEntryActive = true),
        )
        // Secret toString is redacted; list line carries no values.
        assertEquals("VaultSecret(•••)", VaultSecret("u", "p").toString())
        assertEquals(
            "app: Example", meta().listLine(),
        )
    }

    // ---- secure entry flow ----

    @Test
    fun entryFlowCollectsAndMasks() {
        // Legacy label without domain = APP lock: only app name,
        // then pattern/password/PIN choice.
        val flow = VaultEntryFlow()
        flow.start("gmail")
        assertTrue(flow.active)
        assertFalse(flow.maskInput)
        val p1 = flow.onMessage("password")
        assertTrue(p1 is VaultEntryFlow.Outcome.Prompt)
        assertTrue(flow.maskInput)
        val p2 = flow.onMessage("s3cret")
        assertTrue(p2 is VaultEntryFlow.Outcome.Prompt)
        assertFalse(flow.maskInput)
        val done = flow.onMessage("haan")
        assertTrue(done is VaultEntryFlow.Outcome.Complete)
        done as VaultEntryFlow.Outcome.Complete
        assertEquals("gmail", done.appLabel)
        assertEquals(VaultLockKind.APP, done.kind)
        assertEquals(VaultUnlockMethod.PASSWORD, done.unlockMethod)
        assertEquals("", done.secret.username)
        assertEquals("s3cret", done.secret.password)
        assertTrue(done.biometricBound)
        assertFalse(flow.active)
    }

    @Test
    fun entryFlowCancelAndNoFingerprint() {
        val flow = VaultEntryFlow()
        flow.start("gmail")
        assertEquals(
            VaultEntryFlow.Outcome.Cancelled,
            flow.onMessage("cancel"),
        )
        assertFalse(flow.active)
        flow.start("gmail")
        flow.onMessage("pin")
        flow.onMessage("1234")
        val done = flow.onMessage("nahi")
            as VaultEntryFlow.Outcome.Complete
        assertFalse(done.biometricBound)
        assertEquals("1234", done.secret.pin)
        assertEquals(VaultUnlockMethod.PIN, done.unlockMethod)
    }

    // ---- field classification ----

    @Test
    fun loginFieldKinds() {
        assertEquals(
            LoginFieldKind.PASSWORD,
            LoginBrain.kindOf(field(label = "Password", isPassword = true)),
        )
        assertEquals(
            LoginFieldKind.EMAIL,
            LoginBrain.kindOf(field(hint = "Email")),
        )
        assertEquals(
            LoginFieldKind.USERNAME,
            LoginBrain.kindOf(field(hint = "Username")),
        )
        assertEquals(
            LoginFieldKind.PHONE,
            LoginBrain.kindOf(field(hint = "Mobile number")),
        )
        assertEquals(
            LoginFieldKind.OTP,
            LoginBrain.kindOf(field(hint = "Verification code")),
        )
        assertEquals(
            LoginFieldKind.CAPTCHA,
            LoginBrain.kindOf(field(hint = "Type the characters")),
        )
    }

    // ---- decision table ----

    @Test
    fun decisionFillWithPackageMatch() {
        val fields = listOf(
            field(hint = "Email"),
            field(label = "Password", isPassword = true),
        )
        val decision = LoginBrain.decide(
            "com.example.app", fields, listOf("Login"), meta(),
        )
        assertTrue(decision is LoginDecision.Fill)
        decision as LoginDecision.Fill
        assertEquals(LoginFieldKind.EMAIL, decision.usernameField?.kind)
        assertEquals(LoginFieldKind.PASSWORD, decision.passwordField?.kind)
        assertFalse(decision.needsBiometricGate)
    }

    @Test
    fun decisionBiometricGateFlag() {
        val fields = listOf(field(label = "Password", isPassword = true))
        val decision = LoginBrain.decide(
            "com.example.app", fields, listOf("Login"),
            meta(biometric = true),
        ) as LoginDecision.Fill
        assertTrue(decision.needsBiometricGate)
    }

    @Test
    fun decisionPackageMismatchRefuses() {
        val fields = listOf(
            field(hint = "Email"),
            field(label = "Password", isPassword = true),
        )
        val decision = LoginBrain.decide(
            "com.other.app", fields, listOf("Login"), meta(),
        )
        assertTrue(decision is LoginDecision.Refuse)
    }

    @Test
    fun decisionProtectedPackageRefuses() {
        val fields = listOf(field(label = "Password", isPassword = true))
        val decision = LoginBrain.decide(
            "com.example.bankapp", fields, listOf("Login"),
            meta(pkg = "com.example.bankapp"),
        )
        assertTrue(decision is LoginDecision.Refuse)
    }

    @Test
    fun decisionNoEntry() {
        val fields = listOf(field(label = "Password", isPassword = true))
        assertEquals(
            LoginDecision.NoVaultEntry,
            LoginBrain.decide(
                "com.example.app", fields, listOf("Login"), null,
            ),
        )
    }

    @Test
    fun decisionCaptchaAndFingerprintAndOtpPause() {
        assertEquals(
            LoginDecision.PauseForCaptcha,
            LoginBrain.decide(
                "com.example.app",
                listOf(field(hint = "Type the characters")),
                listOf("I'm not a robot"),
                meta(),
            ),
        )
        assertEquals(
            LoginDecision.PauseForFingerprint,
            LoginBrain.decide(
                "com.example.app",
                emptyList(),
                listOf("App locked", "Use fingerprint to unlock"),
                meta(),
            ),
        )
        assertEquals(
            LoginDecision.AskOtp,
            LoginBrain.decide(
                "com.example.app",
                listOf(field(hint = "Verification code")),
                listOf("Enter code"),
                meta(),
            ),
        )
    }

    @Test
    fun fingerprintOptionBesideFormIsNotLock() {
        val fields = listOf(
            field(hint = "Email"),
            field(label = "Password", isPassword = true),
        )
        val state = LoginBrain.screenState(
            "com.example.app", fields,
            listOf("Login", "Use fingerprint"),
        )
        assertEquals(LoginScreenState.LOGIN_FORM, state)
    }

    // ---- pause/resume machine ----

    @Test
    fun pauseTellsOnceAndResumes() {
        val session = LoginSession("gmail")
        val msg = session.pauseFor(LoginDecision.PauseForFingerprint)
        assertTrue(msg!!.contains("fingerprint"))
        assertTrue(session.paused)
        // Tell once: same pause again is silent.
        assertNull(session.pauseFor(LoginDecision.PauseForFingerprint))
        // Still locked: no resume.
        assertFalse(
            session.onScreenObserved(LoginScreenState.BIOMETRIC_LOCK),
        )
        assertTrue(session.paused)
        // Unlocked screen: resume automatically.
        assertTrue(
            session.onScreenObserved(LoginScreenState.LOGIN_FORM),
        )
        assertEquals(LoginSession.State.RESUMING, session.state)
    }

    @Test
    fun captchaPauseResume() {
        val session = LoginSession("gmail")
        assertTrue(
            session.pauseFor(LoginDecision.PauseForCaptcha)!!
                .contains("Captcha"),
        )
        assertFalse(
            session.onScreenObserved(LoginScreenState.CAPTCHA_CHALLENGE),
        )
        assertTrue(session.onScreenObserved(LoginScreenState.NO_LOGIN))
    }

    // ---- PIN/password alternative (owner order) ----

    @Test
    fun pinFieldKind() {
        assertEquals(
            LoginFieldKind.APP_PIN,
            LoginBrain.kindOf(field(label = "Enter PIN", isPassword = true)),
        )
        assertEquals(
            LoginFieldKind.APP_PIN,
            LoginBrain.kindOf(field(viewId = "app_pin_input")),
        )
        // Numeric password inputType: class number + variation.
        val numeric = FieldDescriptor(
            label = null, hint = null, viewId = null,
            className = "android.widget.EditText",
            inputType = 0x00000002 or 0x00000010,
            isPassword = true,
        )
        assertEquals(LoginFieldKind.APP_PIN, LoginBrain.kindOf(numeric))
    }

    @Test
    fun pinAlternativeLabelsPatternRefused() {
        assertTrue(PinAlternative.isAlternativeLabel("Use PIN"))
        assertTrue(
            PinAlternative.isAlternativeLabel("Use password instead"),
        )
        assertFalse(PinAlternative.isAlternativeLabel("Use pattern"))
        assertFalse(
            PinAlternative.isAlternativeLabel("Draw your pattern"),
        )
        assertFalse(PinAlternative.isAlternativeLabel("Fingerprint"))
    }

    @Test
    fun decisionPinAlternativeBeatsFingerprintPause() {
        val decision = LoginBrain.decide(
            "com.example.app",
            emptyList(),
            listOf(
                "App locked", "Use fingerprint to unlock", "Use PIN",
            ),
            meta(),
        )
        assertTrue(decision is LoginDecision.UsePinAlternative)
        decision as LoginDecision.UsePinAlternative
        assertEquals("Use PIN", decision.buttonLabel)
        assertNull(decision.pinField)
        assertFalse(decision.needsBiometricGate)
    }

    @Test
    fun decisionPatternOnlyStillPausesForFinger() {
        assertEquals(
            LoginDecision.PauseForFingerprint,
            LoginBrain.decide(
                "com.example.app",
                emptyList(),
                listOf(
                    "App locked", "Use fingerprint to unlock",
                    "Use pattern",
                ),
                meta(),
            ),
        )
    }

    @Test
    fun decisionPinAlternativeGuards() {
        val texts = listOf(
            "App locked", "Use fingerprint to unlock", "Use PIN",
        )
        // No vault entry: pause for finger, nothing to fill with.
        assertEquals(
            LoginDecision.PauseForFingerprint,
            LoginBrain.decide("com.example.app", emptyList(), texts, null),
        )
        // Entry bound to another package: never fill here.
        assertEquals(
            LoginDecision.PauseForFingerprint,
            LoginBrain.decide(
                "com.other.app", emptyList(), texts, meta(),
            ),
        )
        // Biometric-bound entry: gate still required first.
        val gated = LoginBrain.decide(
            "com.example.app", emptyList(), texts,
            meta(biometric = true),
        ) as LoginDecision.UsePinAlternative
        assertTrue(gated.needsBiometricGate)
        // Device lock screen is protected, never a PIN route.
        assertTrue(
            LoginBrain.decide(
                "com.android.systemui",
                listOf(field(label = "Enter PIN", isPassword = true)),
                listOf("Use PIN"),
                meta(pkg = "com.android.systemui"),
            ) is LoginDecision.Refuse,
        )
    }

    @Test
    fun decisionPinFieldOpenFills() {
        val decision = LoginBrain.decide(
            "com.example.app",
            listOf(field(label = "Enter PIN", isPassword = true)),
            listOf("App locked", "Use fingerprint"),
            meta(),
        )
        assertTrue(decision is LoginDecision.Fill)
        decision as LoginDecision.Fill
        assertEquals(LoginFieldKind.APP_PIN, decision.pinField?.kind)
    }

    @Test
    fun otpShape() {
        assertEquals("123456", LoginBrain.normaliseOtp("123 456"))
        assertEquals("1234", LoginBrain.normaliseOtp("1234"))
        assertNull(LoginBrain.normaliseOtp("12"))
        assertNull(LoginBrain.normaliseOtp("hello"))
        assertNull(LoginBrain.normaliseOtp("123456789"))
    }
}
