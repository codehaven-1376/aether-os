package com.aetheros.jnillm

/**
 * Bridge to libaether_native.so (see src/main/cpp/aether_native.cpp).
 *
 * The native library is an accelerator, never a hard dependency: if it fails
 * to load (unit tests on the host JVM, an unsupported ABI, a stripped build),
 * [hashString] and [zobristMix] fall back to pure-Kotlin implementations that
 * perform the exact same arithmetic, so hash values are identical either way.
 * That identity matters: screen hashes persisted in the UI graph must not
 * change just because the .so happened to load on one run and not another.
 */
object NativeBridge {

    /** True when libaether_native.so loaded successfully in this process. */
    val isNativeAvailable: Boolean = try {
        System.loadLibrary("aether_native")
        true
    } catch (t: Throwable) {
        // UnsatisfiedLinkError on host JVM unit tests / missing ABI slice.
        false
    }

    /** FNV-1a 64 over UTF-16 code units + splitmix64 finalizer. Native only; prefer [hashString]. */
    external fun nativeHashString(input: String): Long

    /** splitmix64(seed xor value). Native only; prefer [zobristMix]. */
    external fun nativeZobristMix(seed: Long, value: Long): Long

    /**
     * One axis of a cubic Bezier at parameter [t] (clamped to [0, 1] natively).
     * No Kotlin wrapper is exposed; callers that need a fallback should check
     * [isNativeAvailable] first — calling this without the library throws
     * [UnsatisfiedLinkError].
     */
    external fun nativeBezierPoint(t: Float, p0: Float, p1: Float, p2: Float, p3: Float): Float

    /** Hash [input] natively when possible, otherwise with the identical Kotlin fallback. */
    fun hashString(input: String): Long =
        if (isNativeAvailable) nativeHashString(input) else fallbackHashString(input)

    /** Mix [value] into a running Zobrist [seed], natively when possible. */
    fun zobristMix(seed: Long, value: Long): Long =
        if (isNativeAvailable) nativeZobristMix(seed, value) else splitmix64(seed xor value)

    // ---- Kotlin fallbacks: bit-identical to aether_native.cpp ----

    private fun fallbackHashString(input: String): Long {
        var hash = FNV_OFFSET_BASIS
        for (ch in input) {
            hash = hash xor ch.code.toLong()
            hash *= FNV_PRIME
        }
        return splitmix64(hash)
    }

    private fun splitmix64(x: Long): Long {
        var z = x + GOLDEN_GAMMA
        z = (z xor (z ushr 30)) * MIX_MULTIPLIER_1
        z = (z xor (z ushr 27)) * MIX_MULTIPLIER_2
        return z xor (z ushr 31)
    }

    // 0xcbf29ce484222325 / 0x9e3779b97f4a7c15 / 0xbf58476d1ce4e5b9 /
    // 0x94d049bb133111eb written as signed decimals: Kotlin hex literals
    // above Long.MAX_VALUE do not compile without an unsigned type.
    private const val FNV_OFFSET_BASIS: Long = -3750763034362895579L
    private const val FNV_PRIME: Long = 0x100000001b3L
    private const val GOLDEN_GAMMA: Long = -7046029254386353131L
    private const val MIX_MULTIPLIER_1: Long = -4658895280553007687L
    private const val MIX_MULTIPLIER_2: Long = -7723592293110705685L
}
