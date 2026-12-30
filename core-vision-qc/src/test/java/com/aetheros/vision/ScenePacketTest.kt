package com.aetheros.vision

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.aetheros.common.WorkerMesh
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ScenePacketTest {

    private fun element(
        text: String,
        left: Int,
        top: Int,
        source: EyeSource = EyeSource.TREE,
        confidence: Float = 1.0f,
        clickable: Boolean = true,
    ) = EyeElement(text, Bounds(left, top, left + 200, top + 60), source, confidence, clickable)

    private fun screen(count: Int = 40): EyeFrame {
        val elements = (0 until count).map { i ->
            element(
                text = "Item number $i",
                left = if (i % 2 == 0) 40 else 560,
                top = 100 + (i / 2) * 110,
                source = if (i % 5 == 0) EyeSource.OCR else EyeSource.TREE,
                confidence = if (i % 5 == 0) 0.9f else 1.0f,
            )
        }
        return EyeFrame("com.example.app", 123456789L, elements, -987654321L)
    }

    @Test
    fun roundTripPreservesTextFlagsAndBoundsWithinQuantization() {
        val frame = screen()
        val decoded = ScenePacket.decode(
            ScenePacket.encode(frame, screenWidth = 1080, screenHeight = 2400),
        )
        assertEquals(frame.packageName, decoded.packageName)
        assertEquals(frame.timestampMs, decoded.timestampMs)
        assertEquals(frame.screenHash, decoded.screenHash)
        assertEquals(frame.elements.size, decoded.elements.size)
        val byText = decoded.elements.associateBy { it.text }
        frame.elements.forEach { original ->
            val copy = byText.getValue(original.text)
            assertEquals(original.source, copy.source)
            assertEquals(original.clickable, copy.clickable)
            assertTrue(kotlin.math.abs(original.bounds.left - copy.bounds.left) <= 2)
            assertTrue(kotlin.math.abs(original.bounds.top - copy.bounds.top) <= 3)
            assertTrue(kotlin.math.abs(original.bounds.width - copy.bounds.width) <= 2)
            assertTrue(kotlin.math.abs(original.confidence - copy.confidence) < 0.01f)
        }
    }

    @Test
    fun encodingIsDeterministic() {
        val frame = screen()
        val shuffled = frame.copy(elements = frame.elements.reversed())
        assertTrue(
            ScenePacket.encode(frame, screenWidth = 1080, screenHeight = 2400)
                .contentEquals(
                    ScenePacket.encode(shuffled, screenWidth = 1080, screenHeight = 2400),
                ),
        )
    }

    @Test
    fun deltaIsMuchSmallerThanFullAndRoundTrips() {
        val before = screen()
        // One element moves, one disappears, one appears; 37 unchanged.
        val afterElements = before.elements.drop(1).map {
            if (it.text == "Item number 10") {
                it.copy(bounds = Bounds(40, 400, 240, 460))
            } else {
                it
            }
        } + element("Brand new", 40, 2200)
        val after = before.copy(
            timestampMs = before.timestampMs + 1000,
            elements = afterElements,
            screenHash = 42L,
        )
        val full = ScenePacket.encode(after, screenWidth = 1080, screenHeight = 2400)
        val delta = ScenePacket.encode(
            after, previous = before, screenWidth = 1080, screenHeight = 2400,
        )
        assertTrue(
            "delta ${delta.size}B should be far below full ${full.size}B",
            delta.size < full.size / 2,
        )
        val decoded = ScenePacket.decode(delta, previous = before)
        assertEquals(after.elements.size, decoded.elements.size)
        assertEquals(42L, decoded.screenHash)
        assertTrue(decoded.elements.any { it.text == "Brand new" })
        assertTrue(decoded.elements.none { it.text == "Item number 0" })
        val moved = decoded.elements.first { it.text == "Item number 10" }
        assertTrue(kotlin.math.abs(moved.bounds.top - 400) <= 3)
    }

    @Test
    fun packetAndTextAreTinyVersusScreenshotPixels() {
        val frame = screen(40)
        val packet = ScenePacket.encode(frame, screenWidth = 1080, screenHeight = 2400)
        val text = ScenePacket.renderText(frame)
        // 768px screenshot raw RGB, the Tier-2 input shape.
        val screenshotBytes = ScenePacket.screenshotRawBytes(768, 1707)
        assertTrue(
            "packet ${packet.size}B vs screenshot ${screenshotBytes}B",
            packet.size < screenshotBytes / 100,
        )
        assertTrue(
            "packet ${packet.size}B for 40 elements should stay under 1.5KB",
            packet.size < 1500,
        )
        assertTrue(
            "text rendering ${text.length} chars should stay under 2.5KB",
            text.length < 2500,
        )
        assertTrue(text.lines().any { it.contains("|Item number 3|") })
    }

    @Test
    fun renderTextEscapesPipesAndCapsElements() {
        val frame = EyeFrame(
            "com.example.app", 0L,
            listOf(element("a|b\nc", 0, 0)) + screen(100).elements,
            0L,
        )
        val text = ScenePacket.renderText(frame, maxElements = 80)
        assertEquals(81, text.trim().lines().size) // header + 80
        assertTrue(text.contains("a b c"))
    }

    // Tier policy --------------------------------------------------------

    @Test
    fun tier0ExactKnownAndHighGroundingActWithoutModel() {
        assertEquals(
            JudgeTier.TIER0_EXACT,
            JudgeTierPolicy.decide(
                JudgeContext(exactLabel = true, elementCount = 20, modelReady = false),
            ),
        )
        assertEquals(
            JudgeTier.TIER0_EXACT,
            JudgeTierPolicy.decide(
                JudgeContext(knownScreen = true, elementCount = 20, modelReady = true),
            ),
        )
        assertEquals(
            JudgeTier.TIER0_EXACT,
            JudgeTierPolicy.decide(
                JudgeContext(
                    groundingScore = 0.95f, groundingMargin = 0.2f,
                    elementCount = 20, modelReady = true,
                ),
            ),
        )
    }

    @Test
    fun tier1IsDefaultJudgeAndTier2ForSparseScreens() {
        assertEquals(
            JudgeTier.TIER1_PACKET,
            JudgeTierPolicy.decide(
                JudgeContext(
                    groundingScore = 0.7f, groundingMargin = 0.2f,
                    elementCount = 20, modelReady = true,
                ),
            ),
        )
        assertEquals(
            JudgeTier.TIER2_PIXEL,
            JudgeTierPolicy.decide(
                JudgeContext(elementCount = 1, modelReady = true),
            ),
        )
    }

    @Test
    fun modelNotReadyKeepsPreviousRule() {
        assertEquals(
            JudgeTier.NOT_READY_PROCEED,
            JudgeTierPolicy.decide(
                JudgeContext(elementCount = 20, modelReady = false, highConfidence = true),
            ),
        )
        assertEquals(
            JudgeTier.NOT_READY_ASK,
            JudgeTierPolicy.decide(
                JudgeContext(elementCount = 20, modelReady = false, highConfidence = false),
            ),
        )
    }

    @Test
    fun parallelEncodingIsByteIdentical() = runBlocking {
        val mesh = WorkerMesh(parallelism = 4, queueCapacityPerLane = 256)
        try {
            val frame = screen(200)
            val previous = screen(200).copy(
                elements = screen(200).elements.drop(5),
            )
            assertArrayEquals(
                ScenePacket.encode(frame),
                ScenePacket.encodeParallel(frame, mesh = mesh),
            )
            assertArrayEquals(
                ScenePacket.encode(frame, previous),
                ScenePacket.encodeParallel(frame, previous, mesh = mesh),
            )
        } finally {
            mesh.close()
        }
    }

    @Test
    fun tier1RejectionEscalatesToPixelsApprovalActs() {
        assertEquals(null, JudgeTierPolicy.afterTier1(approved = true))
        assertEquals(JudgeTier.TIER2_PIXEL, JudgeTierPolicy.afterTier1(approved = false))
    }
}
