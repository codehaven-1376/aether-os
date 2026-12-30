package com.aetheros.reflex

/**
 * 64-bit deterministic screen hash over the canonicalized node tree.
 *
 * Each node contributes its stable fields — class name, view id, masked text,
 * masked content description, clickable/enabled flags, and bounds bucketed to an
 * 8px grid (so sub-pixel layout jitter does not change the hash) — mixed with its
 * depth and sibling index so structure matters, not just the multiset of nodes.
 * Mixing uses the splitmix64 finalizer; string hashing is FNV-1a 64. Both are
 * fixed algorithms with no seed or platform dependence: the same tree always
 * produces the same hash, on any device, across restarts.
 *
 * Because the tree is canonicalized first, a clock-only (or percentage, counter,
 * ad-label) change produces the identical hash.
 */
object ZobristHasher {

    private const val BOUNDS_BUCKET_PX = 8

    private val GOLDEN: ULong = 0x9E3779B97F4A7C15uL
    private val FNV_OFFSET: ULong = 0xcbf29ce484222325uL
    private val FNV_PRIME: ULong = 0x00000100000001b3uL

    fun hash(root: UiNodeSnapshot?): Long {
        val canonical = root?.let { Canonicalizer.canonicalize(it) }
            ?: return splitmix64(0uL).toLong()
        var state: ULong = GOLDEN
        state = mixNode(state, canonical, depth = 0, siblingIndex = 0)
        return splitmix64(state).toLong()
    }

    /** Lowercase 16-digit hex form of [hash], e.g. for logs and the UI graph key. */
    fun hashHex(root: UiNodeSnapshot?): String = "%016x".format(hash(root))

    private fun mixNode(stateIn: ULong, node: UiNodeSnapshot, depth: Int, siblingIndex: Int): ULong {
        var state = stateIn
        state = mix(state, depth.toULong() * GOLDEN + siblingIndex.toULong())
        state = mix(state, hashString(node.className))
        state = mix(state, hashString(node.viewId))
        state = mix(state, hashString(node.text))
        state = mix(state, hashString(node.contentDescription))
        var flags = 0uL
        if (node.clickable) flags = flags or 1uL
        if (node.enabled) flags = flags or 2uL
        if (node.visible) flags = flags or 4uL
        state = mix(state, flags)
        state = mix(state, bucket(node.bounds.left))
        state = mix(state, bucket(node.bounds.top))
        state = mix(state, bucket(node.bounds.right))
        state = mix(state, bucket(node.bounds.bottom))
        state = mix(state, node.children.size.toULong())
        node.children.forEachIndexed { index, child ->
            state = mixNode(state, child, depth + 1, index)
        }
        // Close the subtree so a node moving between parents changes the hash.
        state = mix(state, GOLDEN.inv() xor depth.toULong())
        return state
    }

    private fun bucket(px: Int): ULong =
        Math.floorDiv(px, BOUNDS_BUCKET_PX).toLong().toULong()

    private fun hashString(value: String?): ULong {
        if (value == null) return 0uL
        var hash = FNV_OFFSET
        for (ch in value) {
            hash = hash xor ch.code.toULong()
            hash *= FNV_PRIME
        }
        // Distinguish "" from null and from a single NUL-ish char.
        return hash xor value.length.toULong()
    }

    private fun mix(state: ULong, value: ULong): ULong =
        splitmix64(state xor (value + GOLDEN + (state shl 6) + (state shr 2)))

    /** splitmix64 finalizer: strong avalanche for sequential inputs. */
    private fun splitmix64(input: ULong): ULong {
        var z = input + GOLDEN
        z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9uL
        z = (z xor (z shr 27)) * 0x94D049BB133111EBuL
        return z xor (z shr 31)
    }
}
