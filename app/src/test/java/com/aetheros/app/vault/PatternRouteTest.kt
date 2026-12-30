package com.aetheros.app.vault

import com.aetheros.common.Bounds
import com.aetheros.reflex.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pattern route pure logic: sequence parse/validate, dot
 * identity mapping, decision table. The route is identity-only:
 * app-level pattern, fingerprint-bound entry, one attempt.
 */
class PatternRouteTest {

    private fun meta(
        pkg: String? = "com.example.app",
        biometric: Boolean = true,
        hasPattern: Boolean = true,
    ) = VaultEntryMeta(
        appKey = "example",
        label = "Example",
        packageName = pkg,
        biometricBound = biometric,
        hasPattern = hasPattern,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    /** 3x3 grid of hinted, clickable, uniquely identified dots. */
    private fun dotNodes(
        clickable: Boolean = true,
        uniqueIds: Boolean = true,
    ): List<UiNodeSnapshot> = (0 until 9).map { i ->
        val col = i % 3
        val row = i / 3
        UiNodeSnapshot(
            text = null,
            contentDescription = if (uniqueIds) {
                "pattern dot ${i + 1}"
            } else {
                "pattern dot"
            },
            className = "android.view.View",
            viewId = if (uniqueIds) {
                "com.example.app:id/pattern_dot_${i + 1}"
            } else {
                "com.example.app:id/pattern_dot"
            },
            bounds = Bounds(
                left = 100 + col * 200,
                top = 400 + row * 200,
                right = 220 + col * 200,
                bottom = 520 + row * 200,
            ),
            clickable = clickable,
            visible = true,
            enabled = true,
        )
    }

    // ---- sequence parse / validate ----

    @Test
    fun sequenceParsesAllForms() {
        val expected = listOf(1, 2, 5, 8)
        assertEquals(expected, PatternBrain.parseSequence("1-2-5-8"))
        assertEquals(expected, PatternBrain.parseSequence("1258"))
        assertEquals(expected, PatternBrain.parseSequence("1,2,5,8"))
        assertEquals(expected, PatternBrain.parseSequence("1 2 5 8"))
        assertEquals(
            "1-2-5-8",
            PatternBrain.formatSequence(expected),
        )
    }

    @Test
    fun sequenceRejectsInvalid() {
        assertNull(PatternBrain.parseSequence("123")) // too short
        assertNull(PatternBrain.parseSequence("1125")) // repeat
        assertNull(PatternBrain.parseSequence("1205")) // 0 not a dot
        assertNull(PatternBrain.parseSequence("password1"))
        assertNull(PatternBrain.parseSequence(""))
        assertNull(PatternBrain.parseSequence("nahi"))
    }

    @Test
    fun sequenceAcceptsNineDots() {
        assertEquals(
            listOf(1, 2, 3, 6, 9, 8, 7, 4, 5),
            PatternBrain.parseSequence("1-2-3-6-9-8-7-4-5"),
        )
    }

    // ---- dot identity mapping ----

    @Test
    fun dotsDetectedInGridOrder() {
        val dots = PatternBrain.detectDots(dotNodes().reversed())
        assertEquals(9, dots.size)
        assertEquals((1..9).toList(), dots.map { it.position })
        assertTrue(dots.all { it.hasIdentityAction })
        // Position 1 is top-left, 9 is bottom-right.
        assertTrue(
            dots.first().node.bounds.left <
                dots.last().node.bounds.left,
        )
        assertTrue(
            dots.first().node.bounds.top <
                dots.last().node.bounds.top,
        )
    }

    @Test
    fun sequenceMapsToDotIdentities() {
        val dots = PatternBrain.detectDots(dotNodes())
        val mapped = PatternBrain.mapSequence(
            listOf(1, 2, 5, 8), dots,
        )
        assertEquals(listOf(1, 2, 5, 8), mapped?.map { it.position })
    }

    @Test
    fun identicalDotsHaveNoIdentityAction() {
        // Look-alike dots cannot be re-resolved safely: seen,
        // never acted on.
        val dots = PatternBrain.detectDots(
            dotNodes(uniqueIds = false),
        )
        assertEquals(9, dots.size)
        assertTrue(dots.none { it.hasIdentityAction })
        assertNull(
            PatternBrain.mapSequence(listOf(1, 2, 5, 8), dots),
        )
    }

    @Test
    fun nonClickableDotsHaveNoIdentityAction() {
        val dots = PatternBrain.detectDots(
            dotNodes(clickable = false),
        )
        assertTrue(dots.none { it.hasIdentityAction })
        assertNull(
            PatternBrain.mapSequence(listOf(1, 2, 5, 8), dots),
        )
    }

    @Test
    fun canvasSingleViewHasNoDots() {
        val canvas = listOf(
            UiNodeSnapshot(
                text = null,
                contentDescription = "pattern lock",
                className = "com.example.PatternView",
                viewId = "com.example.app:id/pattern_view",
                bounds = Bounds(100, 400, 700, 1000),
                clickable = false,
                visible = true,
                enabled = true,
            ),
        )
        assertTrue(PatternBrain.detectDots(canvas).isEmpty())
    }

    // ---- decision table ----

    private fun verdict(
        pkg: String = "com.example.app",
        entry: VaultEntryMeta? = meta(),
        hasPattern: Boolean = true,
        dots: List<PatternDot> = PatternBrain.detectDots(dotNodes()),
        sequence: List<Int>? = listOf(1, 2, 5, 8),
    ) = PatternBrain.verdict(pkg, entry, hasPattern, dots, sequence)

    @Test
    fun appPatternAllowed() {
        assertEquals(
            PatternBrain.PatternVerdict.Allowed,
            verdict(),
        )
    }

    @Test
    fun deviceLockScreenRefused() {
        assertTrue(
            verdict(pkg = "com.android.systemui")
                is PatternBrain.PatternVerdict.Refused,
        )
        assertTrue(
            verdict(pkg = "com.android.keyguard")
                is PatternBrain.PatternVerdict.Refused,
        )
    }

    @Test
    fun protectedPackageRefused() {
        assertTrue(
            verdict(pkg = "com.android.settings")
                is PatternBrain.PatternVerdict.Refused,
        )
    }

    @Test
    fun noBiometricBindingRefused() {
        assertTrue(
            verdict(entry = meta(biometric = false))
                is PatternBrain.PatternVerdict.Refused,
        )
    }

    @Test
    fun noStoredPatternRefused() {
        assertTrue(
            verdict(hasPattern = false)
                is PatternBrain.PatternVerdict.Refused,
        )
        assertTrue(
            verdict(entry = null)
                is PatternBrain.PatternVerdict.Refused,
        )
    }

    @Test
    fun packageMismatchRefused() {
        assertTrue(
            verdict(pkg = "com.other.app")
                is PatternBrain.PatternVerdict.Refused,
        )
    }

    @Test
    fun dotsWithoutIdentityActionsRefused() {
        val dots = PatternBrain.detectDots(
            dotNodes(clickable = false),
        )
        assertTrue(
            verdict(dots = dots)
                is PatternBrain.PatternVerdict.Refused,
        )
        assertTrue(
            verdict(dots = emptyList())
                is PatternBrain.PatternVerdict.Refused,
        )
    }

    @Test
    fun decisionPatternRouteWhenStoredAndBound() {
        val dots = PatternBrain.detectDots(dotNodes())
        val decision = LoginBrain.decide(
            "com.example.app",
            emptyList(),
            listOf("App locked", "Use fingerprint to unlock"),
            meta(),
            patternDots = dots,
        )
        assertTrue(decision is LoginDecision.UsePatternAlternative)
        // No stored pattern: pause for finger as before.
        assertEquals(
            LoginDecision.PauseForFingerprint,
            LoginBrain.decide(
                "com.example.app",
                emptyList(),
                listOf(
                    "App locked", "Use fingerprint to unlock",
                    "Use pattern",
                ),
                meta(hasPattern = false),
                patternDots = dots,
            ),
        )
        // Pattern without fingerprint binding: never runs.
        assertEquals(
            LoginDecision.PauseForFingerprint,
            LoginBrain.decide(
                "com.example.app",
                emptyList(),
                listOf("App locked", "Use fingerprint to unlock"),
                meta(biometric = false),
                patternDots = dots,
            ),
        )
        // Device lock screen: refused, never a pattern route.
        assertTrue(
            LoginBrain.decide(
                "com.android.systemui",
                emptyList(),
                listOf("Use pattern"),
                meta(pkg = "com.android.systemui"),
                patternDots = dots,
            ) is LoginDecision.Refuse,
        )
    }

    @Test
    fun entryFlowPatternForcesFingerprint() {
        val flow = VaultEntryFlow()
        flow.start("example")
        flow.onMessage("user")
        flow.onMessage("pass")
        flow.onMessage("nahi") // no PIN
        assertTrue(flow.maskInput) // pattern step masked
        val prompt = flow.onMessage("1-2-5-8")
        assertTrue(prompt is VaultEntryFlow.Outcome.Prompt)
        // Even answering "nahi", pattern forces fingerprint.
        val done = flow.onMessage("nahi")
            as VaultEntryFlow.Outcome.Complete
        assertEquals("1-2-5-8", done.secret.pattern)
        assertTrue(done.biometricBound)
    }

    @Test
    fun entryFlowRejectsBadPattern() {
        val flow = VaultEntryFlow()
        flow.start("example")
        flow.onMessage("user")
        flow.onMessage("pass")
        flow.onMessage("nahi")
        val prompt = flow.onMessage("1125")
        assertTrue(prompt is VaultEntryFlow.Outcome.Prompt)
        assertTrue(flow.active) // still collecting, nothing stored
    }

    @Test
    fun patternLabelsDetected() {
        assertTrue(PatternBrain.isPatternLabel("Use pattern instead"))
        assertTrue(PatternBrain.isPatternLabel("Enter pattern"))
        assertEquals(
            "Use pattern instead",
            PatternBrain.findPatternLabel(
                listOf("Use fingerprint", "Use pattern instead"),
            ),
        )
        assertNull(
            PatternBrain.findPatternLabel(listOf("Use PIN")),
        )
    }
}
