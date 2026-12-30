package com.aetheros.jnillm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Runs on the host JVM, where libaether_native.so does not exist: every call
 * here exercises the pure-Kotlin fallback, which must be deterministic and
 * bit-identical to the native implementation.
 */
class NativeBridgeTest {

    @Test
    fun `native library is absent in host unit tests`() {
        assertFalse(NativeBridge.isNativeAvailable)
    }

    @Test
    fun `fallback hash is deterministic`() {
        val first = NativeBridge.hashString("com.example.app|Settings|10,20,110,120")
        repeat(100) {
            assertEquals(first, NativeBridge.hashString("com.example.app|Settings|10,20,110,120"))
        }
        assertEquals(NativeBridge.hashString(""), NativeBridge.hashString(""))
    }

    @Test
    fun `different inputs hash differently`() {
        assertNotEquals(NativeBridge.hashString("Settings"), NativeBridge.hashString("Setting"))
        assertNotEquals(NativeBridge.hashString("a"), NativeBridge.hashString("b"))
        assertNotEquals(NativeBridge.hashString("ab"), NativeBridge.hashString("ba"))
    }

    @Test
    fun `zobrist mix is deterministic and order sensitive`() {
        val seed = 0x123456789L
        val a = NativeBridge.hashString("node-a")
        val b = NativeBridge.hashString("node-b")

        val ab = NativeBridge.zobristMix(NativeBridge.zobristMix(seed, a), b)
        val abAgain = NativeBridge.zobristMix(NativeBridge.zobristMix(seed, a), b)
        val ba = NativeBridge.zobristMix(NativeBridge.zobristMix(seed, b), a)

        assertEquals(ab, abAgain)
        assertNotEquals(ab, ba)
        assertNotEquals(seed, NativeBridge.zobristMix(seed, a))
    }
}
