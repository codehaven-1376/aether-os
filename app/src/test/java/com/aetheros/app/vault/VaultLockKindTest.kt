package com.aetheros.app.vault

import com.aetheros.app.brain.FieldDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2 locks: WEB = URL+identifier+password, APP = name+unlock. */
class VaultLockKindTest {

    private fun meta(
        label: String,
        domain: String? = null,
        kind: VaultLockKind? = null,
        pkg: String? = "com.example.app",
    ) = VaultEntryMeta(
        appKey = VaultCommands.entryKey(label, kind),
        label = label,
        packageName = pkg,
        domain = domain,
        biometricBound = false,
        kind = kind,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    private fun passwordField() = FieldDescriptor(
        label = "Password",
        className = "android.widget.EditText",
        isPassword = true,
    )

    @Test
    fun kindParseAndLegacyCompat() {
        assertEquals(
            VaultCommand.Add("example.com", VaultLockKind.WEB),
            VaultCommands.parse("vault add web example.com"),
        )
        assertEquals(
            VaultCommand.Add("whatsapp", VaultLockKind.APP),
            VaultCommands.parse("vault add app whatsapp"),
        )
        assertEquals(
            VaultCommand.Login("whatsapp", VaultLockKind.APP),
            VaultCommands.parse("vault login app whatsapp"),
        )
        assertEquals(
            VaultCommand.Delete("example.com", VaultLockKind.WEB),
            VaultCommands.parse("vault delete web example.com"),
        )
        // Legacy syntax unchanged, kind inferred.
        assertEquals(
            VaultCommand.Add("gmail"),
            VaultCommands.parse("vault add gmail"),
        )
        assertEquals(
            VaultLockKind.WEB,
            VaultCommands.kindFor("example.com", null),
        )
        assertEquals(
            VaultLockKind.APP,
            VaultCommands.kindFor("whatsapp", null),
        )
        // Same name, two locks, two keys: no collision.
        assertEquals(
            "web:example.com",
            VaultCommands.entryKey("example.com", VaultLockKind.WEB),
        )
        assertEquals(
            "example-com",
            VaultCommands.entryKey("example.com", VaultLockKind.APP),
        )
    }

    @Test
    fun legacyMigrationDerivesKind() {
        // Pre-2-lock entries: kind null on disk.
        assertEquals(
            VaultLockKind.WEB,
            meta("example.com", domain = "example.com").lockKind,
        )
        assertEquals(
            VaultLockKind.APP,
            meta("whatsapp").lockKind,
        )
        assertEquals("web: example.com", meta(
            "example.com", domain = "example.com",
        ).listLine())
        assertEquals("app: whatsapp", meta("whatsapp").listLine())
    }

    @Test
    fun webFlowCollectsIdentifierAndPassword() {
        val flow = VaultEntryFlow()
        flow.start("example.com", VaultLockKind.WEB)
        flow.onMessage("03001234567")
        assertTrue(flow.maskInput)
        flow.onMessage("s3cret")
        flow.onMessage("nahi") // no PIN
        val done = flow.onMessage("nahi")
            as VaultEntryFlow.Outcome.Complete
        assertEquals(VaultLockKind.WEB, done.kind)
        assertEquals("03001234567", done.secret.username)
        assertEquals("s3cret", done.secret.password)
        assertEquals("", done.secret.pattern)
    }

    @Test
    fun appPatternDrawConfirmAndMismatch() {
        val flow = VaultEntryFlow()
        flow.start("whatsapp", VaultLockKind.APP)
        flow.onMessage("pattern")
        assertTrue(flow.patternCaptureActive)
        val confirm = flow.onPatternDrawn(listOf(1, 2, 5, 8))
        assertTrue(confirm is VaultEntryFlow.Outcome.Prompt)
        // Mismatch restarts capture, nothing stored.
        val mismatch = flow.onPatternDrawn(listOf(1, 2, 5, 9))
        assertTrue(mismatch is VaultEntryFlow.Outcome.Prompt)
        assertTrue(flow.patternCaptureActive)
        flow.onPatternDrawn(listOf(1, 2, 5, 8))
        flow.onPatternDrawn(listOf(1, 2, 5, 8))
        val done = flow.onMessage("haan")
            as VaultEntryFlow.Outcome.Complete
        assertEquals(VaultLockKind.APP, done.kind)
        assertEquals(VaultUnlockMethod.PATTERN, done.unlockMethod)
        assertEquals("1-2-5-8", done.secret.pattern)
        assertEquals("", done.secret.username)
        // Pattern entries always fingerprint-bound.
        assertTrue(done.biometricBound)
    }

    @Test
    fun patternCaptureRejectsInvalid() {
        val capture = PatternCapture()
        assertEquals(
            PatternCapture.Result.Invalid,
            capture.onDrawn(listOf(1, 2, 3)),
        )
        assertEquals(
            PatternCapture.Result.Invalid,
            capture.onDrawn(listOf(1, 2, 2, 5)),
        )
        assertEquals(
            PatternCapture.Result.NeedConfirm,
            capture.onDrawn(listOf(1, 2, 5, 8)),
        )
        assertEquals(
            PatternCapture.Result.Mismatch,
            capture.onDrawn(listOf(9, 8, 5, 2)),
        )
    }

    @Test
    fun webAppGuardSeparation() {
        val webEntry = meta(
            "example.com",
            domain = "example.com",
            kind = VaultLockKind.WEB,
            pkg = null,
        )
        val appEntry = meta("whatsapp", kind = VaultLockKind.APP)
        // WEB entry never fills in app table.
        assertTrue(
            LoginBrain.decide(
                "com.example.app",
                listOf(passwordField()),
                listOf("Login"),
                webEntry,
            ) is LoginDecision.Refuse,
        )
        // APP entry never fills in web table.
        assertTrue(
            LoginBrain.decideWeb(
                "com.android.chrome",
                listOf(passwordField()),
                listOf("example.com", "Login"),
                appEntry,
            ) is LoginDecision.Refuse,
        )
        // Pattern route refuses WEB entries.
        assertTrue(
            PatternBrain.verdict(
                packageName = "com.example.app",
                entry = webEntry.copy(biometricBound = true),
                hasStoredPattern = true,
                dots = emptyList(),
                sequence = listOf(1, 2, 5, 8),
            ) is PatternBrain.PatternVerdict.Refused,
        )
    }
}
