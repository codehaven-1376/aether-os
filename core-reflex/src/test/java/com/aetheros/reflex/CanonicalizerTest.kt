package com.aetheros.reflex

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalizerTest {

    @Test
    fun `volatile text is detected`() {
        assertTrue(Canonicalizer.isVolatile("12:45 PM"))
        assertTrue(Canonicalizer.isVolatile("9:05"))
        assertTrue(Canonicalizer.isVolatile("30/12/2026"))
        assertTrue(Canonicalizer.isVolatile("85%"))
        assertTrue(Canonicalizer.isVolatile("Sponsored"))
        assertTrue(Canonicalizer.isVolatile("42"))
        assertTrue(Canonicalizer.isVolatile("5 min ago"))
    }

    @Test
    fun `stable text is not volatile`() {
        assertFalse(Canonicalizer.isVolatile("Settings"))
        assertFalse(Canonicalizer.isVolatile("Play"))
        assertFalse(Canonicalizer.isVolatile("Market"))
        assertFalse(Canonicalizer.isVolatile(null))
        assertFalse(Canonicalizer.isVolatile("  "))
    }

    @Test
    fun `canonicalize masks clock and keeps stable text`() {
        val canonical = Canonicalizer.canonicalize(TestFixtures.screenRoot(clockText = "12:45 PM"))
        val texts = canonical!!.flatten().mapNotNull { it.text }
        assertTrue(texts.contains("<time>"))
        assertTrue(texts.contains("Play"))
        assertFalse(texts.any { it.contains("12:45") })
    }

    @Test
    fun `invisible nodes are dropped`() {
        val root = TestFixtures.node(
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                TestFixtures.node(text = "Visible", bounds = Bounds(0, 0, 200, 80)),
                TestFixtures.node(text = "Hidden", bounds = Bounds(0, 100, 200, 180), visible = false),
            ),
        )
        val texts = Canonicalizer.canonicalize(root)!!.flatten().mapNotNull { it.text }
        assertEquals(listOf("Visible"), texts)
    }

    @Test
    fun `empty-bounds container promotes its children`() {
        val root = TestFixtures.node(
            bounds = Bounds(0, 0, 0, 0),
            children = listOf(
                TestFixtures.node(text = "Child", bounds = Bounds(0, 0, 200, 80)),
            ),
        )
        val canonical = Canonicalizer.canonicalize(root)
        assertEquals("Child", canonical?.text)
    }

    @Test
    fun `fully invisible tree canonicalizes to null`() {
        val root = TestFixtures.node(text = "Hidden", visible = false)
        assertNull(Canonicalizer.canonicalize(root))
    }
}
