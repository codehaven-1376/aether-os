package com.aetheros.reflex

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZobristHasherTest {

    @Test
    fun `same tree hashes identically`() {
        val a = TestFixtures.screenRoot()
        val b = TestFixtures.screenRoot()
        assertEquals(ZobristHasher.hash(a), ZobristHasher.hash(b))
        assertEquals(ZobristHasher.hashHex(a), ZobristHasher.hashHex(b))
        assertTrue(ZobristHasher.hashHex(a).matches(Regex("[0-9a-f]{16}")))
    }

    @Test
    fun `clock-only change keeps the same hash`() {
        val before = TestFixtures.screenRoot(clockText = "12:45 PM")
        val after = TestFixtures.screenRoot(clockText = "12:46 PM")
        assertEquals(ZobristHasher.hash(before), ZobristHasher.hash(after))
    }

    @Test
    fun `real text change changes the hash`() {
        val before = TestFixtures.screenRoot(buttonText = "Play")
        val after = TestFixtures.screenRoot(buttonText = "Pause")
        assertNotEquals(ZobristHasher.hash(before), ZobristHasher.hash(after))
    }

    @Test
    fun `small bounds jitter within an 8px bucket keeps the same hash`() {
        val a = TestFixtures.node(text = "Play", bounds = Bounds(96, 200, 296, 280), clickable = true)
        val b = TestFixtures.node(text = "Play", bounds = Bounds(100, 204, 300, 284), clickable = true)
        assertEquals(ZobristHasher.hash(a), ZobristHasher.hash(b))
    }

    @Test
    fun `null root hashes deterministically`() {
        assertEquals(ZobristHasher.hash(null), ZobristHasher.hash(null))
    }
}
