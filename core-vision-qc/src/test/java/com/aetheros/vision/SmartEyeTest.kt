package com.aetheros.vision

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartEyeTest {

    private fun element(
        text: String,
        left: Int,
        top: Int,
        source: EyeSource = EyeSource.TREE,
        confidence: Float = 1.0f,
    ) = EyeElement(text, Bounds(left, top, left + 200, top + 60), source, confidence, true)

    // L4 fusion -------------------------------------------------------

    @Test
    fun fusionTreeWinsOverlappingOcr() {
        val tree = listOf(element("Send", 100, 100))
        val ocr = listOf(element("Send", 105, 102, EyeSource.OCR, 0.9f))
        val fused = EyeFusion.fuse(tree, ocr)
        assertEquals(1, fused.size)
        assertEquals(EyeSource.TREE, fused[0].source)
    }

    @Test
    fun fusionKeepsOcrOnlyText() {
        val tree = listOf(element("Inbox", 0, 0))
        val ocr = listOf(element("Canvas Title", 0, 500, EyeSource.OCR, 0.8f))
        val fused = EyeFusion.fuse(tree, ocr)
        assertEquals(2, fused.size)
        assertTrue(fused.any { it.text == "Canvas Title" && it.source == EyeSource.OCR })
    }

    @Test
    fun fusionStrongerOcrReplacesWeaker() {
        val weak = element("Hello", 0, 0, EyeSource.OCR, 0.4f)
        val strong = element("Hello", 4, 2, EyeSource.OCR, 0.95f)
        val fused = EyeFusion.fuse(emptyList(), listOf(weak, strong))
        assertEquals(1, fused.size)
        assertEquals(0.95f, fused[0].confidence, 0.001f)
    }

    @Test
    fun iouIdenticalIsOneDisjointIsZero() {
        val a = Bounds(0, 0, 100, 100)
        assertEquals(1.0f, iou(a, a), 0.001f)
        assertEquals(0f, iou(a, Bounds(200, 200, 300, 300)), 0.001f)
    }

    // L5 grounding ----------------------------------------------------

    @Test
    fun groundingExactText() {
        val elements = listOf(
            element("Ammi", 0, 0),
            element("Ahmed", 0, 100),
            element("Settings", 0, 200),
        )
        val result = EyeGrounding.resolve("Ammi", elements)
        assertFalse(result.needsClarification)
        assertEquals("Ammi", result.element?.text)
    }

    @Test
    fun groundingDescriptionContainingLabel() {
        val elements = listOf(
            element("Send", 0, 0, EyeSource.OCR, 0.9f),
            element("Cancel", 0, 100),
        )
        val result = EyeGrounding.resolve("send wala button", elements)
        assertNotNull(result.element)
        assertEquals("Send", result.element?.text)
    }

    @Test
    fun groundingUnknownAsksInsteadOfGuessing() {
        val elements = listOf(element("Inbox", 0, 0), element("Spam", 0, 100))
        val result = EyeGrounding.resolve("zqxwv kjjh", elements)
        assertTrue(result.needsClarification)
        assertNull(result.element)
    }

    @Test
    fun groundingEmptyElementsAsks() {
        val result = EyeGrounding.resolve("Send", emptyList())
        assertTrue(result.needsClarification)
        assertNull(result.element)
    }

    // L6 delta --------------------------------------------------------

    private fun frame(vararg elements: EyeElement) =
        EyeFrame("com.example", 0L, elements.toList(), 0L)

    @Test
    fun deltaAppearedDisappearedMoved() {
        val before = frame(
            element("Inbox", 0, 0),
            element("Old Banner", 0, 100),
            element("Send", 0, 200),
        )
        val after = frame(
            element("Inbox", 0, 0),
            element("New Message", 0, 100),
            element("Send", 0, 400),
        )
        val delta = EyeDelta.diff(before, after)
        assertTrue(delta.changed)
        assertEquals(listOf("New Message"), delta.appeared.map { it.text })
        assertEquals(listOf("Old Banner"), delta.disappeared.map { it.text })
        assertEquals(listOf("Send"), delta.moved.map { it.second.text })
    }

    @Test
    fun deltaIdenticalFramesUnchanged() {
        val f = frame(element("Inbox", 0, 0), element("Send", 0, 100))
        assertFalse(EyeDelta.diff(f, f).changed)
    }
}
