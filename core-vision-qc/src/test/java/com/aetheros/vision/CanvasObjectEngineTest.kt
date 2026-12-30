package com.aetheros.vision

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasObjectEngineTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /**
     * Synthetic canvas 240x400, no nodes at all: a teal button with
     * white glyph bars, a red square icon, a green sprite. The button
     * can shift right to simulate movement/animation.
     */
    private fun canvas(buttonLeft: Int = 40, withButton: Boolean = true): IntArray {
        val w = 240
        val h = 400
        val pixels = IntArray(w * h) { argb(14, 18, 24) }
        fun rect(left: Int, top: Int, right: Int, bottom: Int, color: Int) {
            for (y in top until bottom) {
                for (x in left until right) pixels[y * w + x] = color
            }
        }
        // Sprite (character/block in a game canvas).
        rect(30, 60, 90, 140, argb(40, 180, 70))
        rect(45, 80, 75, 110, argb(20, 90, 35))
        // Icon: red square, white glyph inside.
        rect(180, 40, 220, 80, argb(210, 50, 50))
        rect(192, 52, 208, 68, argb(245, 245, 245))
        if (withButton) {
            // Button: teal rounded-ish block, white text bars.
            rect(buttonLeft, 300, buttonLeft + 160, 348, argb(0, 194, 168))
            var x = buttonLeft + 45
            while (x < buttonLeft + 115) {
                rect(x, 318, x + 8, 330, argb(245, 245, 245))
                x += 14
            }
        }
        return pixels
    }

    private fun playOcr(buttonLeft: Int = 40): List<EyeElement> = listOf(
        EyeElement(
            "Play",
            Bounds(buttonLeft + 45, 312, buttonLeft + 115, 336),
            EyeSource.OCR, 0.92f, false,
        ),
    )

    @Test
    fun segmentsObjectsAndLabelsVirtualNodesByOcr() {
        val frame = CanvasObjectEngine.segment(
            240, 400, canvas(), ocrElements = playOcr(), timestampMs = 1_000,
        )
        assertTrue("objects segmented", frame.objects.size >= 3)
        val button = frame.objects.firstOrNull { it.label == "Play" }
        assertNotNull("OCR-labelled button object", button)
        assertEquals(CanvasRole.BUTTON, button!!.role)
        assertTrue(button.clickableGuess)
        assertTrue(
            "bounds near drawn button",
            button.bounds.left in 36..44 && button.bounds.top in 296..304,
        )
        assertTrue(
            "icon role guessed",
            frame.objects.any { it.role == CanvasRole.ICON },
        )
        assertTrue(
            "sprite role guessed",
            frame.objects.any { it.role == CanvasRole.SPRITE },
        )
        // Virtual node tree: same shape the router/judge already eat.
        val eyeFrame = frame.toEyeFrame("com.example.game", 42L)
        val play = eyeFrame.elements.first { it.text == "Play" }
        assertEquals(EyeSource.CANVAS, play.source)
        assertTrue(play.clickable)
        assertTrue(
            "identity key carries role+fingerprint for graph memory",
            play.identityKey!!.startsWith("canvas:button:"),
        )
        // ScenePacket treats canvas like any screen, flag round-trips.
        val packet = ScenePacket.encode(eyeFrame)
        val decoded = ScenePacket.decode(packet)
        assertTrue(decoded.elements.any {
            it.text == "Play" && it.source == EyeSource.CANVAS
        })
        assertTrue(ScenePacket.renderText(eyeFrame).contains("Play"))
    }

    @Test
    fun ocrTextOutsideObjectsStillBecomesVirtualNode() {
        val ocr = playOcr() + EyeElement(
            "Score 120", Bounds(20, 180, 110, 200),
            EyeSource.OCR, 0.9f, false,
        )
        val frame = CanvasObjectEngine.segment(
            240, 400, canvas(), ocrElements = ocr, timestampMs = 1_000,
        )
        val score = frame.objects.firstOrNull { it.label == "Score 120" }
        assertNotNull("OCR-only virtual node", score)
        assertTrue(
            score!!.role == CanvasRole.TEXT ||
                score.role == CanvasRole.BUTTON,
        )
    }

    @Test
    fun identityTrackedAcrossMovedFrameWithRelations() {
        val tracker = CanvasObjectTracker()
        val first = tracker.update(
            CanvasObjectEngine.segment(
                240, 400, canvas(buttonLeft = 40),
                ocrElements = playOcr(40), timestampMs = 1_000,
            ),
        )
        val second = tracker.update(
            CanvasObjectEngine.segment(
                240, 400, canvas(buttonLeft = 60),
                ocrElements = playOcr(60), timestampMs = 2_000,
            ),
        )
        val before = first.objects.first { it.label == "Play" }
        val after = second.objects.first { it.label == "Play" }
        assertEquals("same persistent identity", before.id, after.id)
        assertEquals(2, after.seenCount)
        assertTrue("velocity from motion", after.velocityX > 0f)
        assertTrue(
            "moved event emitted",
            second.events.any {
                it.kind == CanvasEventKind.MOVED && it.objectId == after.id
            },
        )
        assertTrue(
            "button is below sprite/icon relations exist",
            second.relations.any {
                it.kind == CanvasRelationKind.BELOW ||
                    it.kind == CanvasRelationKind.ABOVE
            },
        )
    }

    @Test
    fun closedLoopRelocatesMovedObjectNeverOldPosition() {
        val tracker = CanvasObjectTracker()
        val first = tracker.update(
            CanvasObjectEngine.segment(
                240, 400, canvas(buttonLeft = 40),
                ocrElements = playOcr(40), timestampMs = 1_000,
            ),
        )
        val expected = first.virtualNodes().first { it.label == "Play" }
        val fresh = tracker.update(
            CanvasObjectEngine.segment(
                240, 400, canvas(buttonLeft = 60),
                ocrElements = playOcr(60), timestampMs = 2_000,
            ),
        )
        val decision = CanvasClosedLoop.decide(
            expected = expected,
            fresh = fresh,
            previewMatches = true,
            attempt = 0,
        )
        assertEquals(CanvasActKind.DISPATCH, decision.kind)
        assertTrue(
            "identity score clears threshold",
            decision.score >= CanvasObjectEngine.IDENTITY_THRESHOLD,
        )
        val verified = CanvasClosedLoop.verifiedIdentity(decision)
        assertNotNull(verified)
        assertTrue(
            "verified object is the fresh moved one, not the old",
            verified!!.bounds.left in 56..64,
        )
    }

    @Test
    fun mismatchResegmentsThenAsksNeverBlindDispatch() {
        val tracker = CanvasObjectTracker()
        val first = tracker.update(
            CanvasObjectEngine.segment(
                240, 400, canvas(), ocrElements = playOcr(),
                timestampMs = 1_000,
            ),
        )
        val expected = first.virtualNodes().first { it.label == "Play" }
        // Button vanished from the canvas.
        val fresh = tracker.update(
            CanvasObjectEngine.segment(
                240, 400, canvas(withButton = false),
                ocrElements = emptyList(), timestampMs = 2_000,
            ),
        )
        assertTrue(
            "vanished event emitted",
            fresh.events.any { it.kind == CanvasEventKind.VANISHED },
        )
        val retry = CanvasClosedLoop.decide(
            expected, fresh, previewMatches = true, attempt = 0,
        )
        assertEquals(CanvasActKind.RESEGMENT, retry.kind)
        val exhausted = CanvasClosedLoop.decide(
            expected, fresh, previewMatches = true,
            attempt = CanvasClosedLoop.MAX_ATTEMPTS,
        )
        assertEquals(CanvasActKind.ASK_JUDGE, exhausted.kind)
        assertTrue(
            "no verified identity on mismatch",
            CanvasClosedLoop.verifiedIdentity(exhausted) == null,
        )
        // Preview disagreement also blocks dispatch.
        val present = tracker.update(
            CanvasObjectEngine.segment(
                240, 400, canvas(), ocrElements = playOcr(),
                timestampMs = 3_000,
            ),
        )
        val previewBlocked = CanvasClosedLoop.decide(
            expected, present, previewMatches = false, attempt = 0,
        )
        assertEquals(CanvasActKind.RESEGMENT, previewBlocked.kind)
    }
}
