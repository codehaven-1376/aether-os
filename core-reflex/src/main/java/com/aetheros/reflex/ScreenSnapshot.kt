package com.aetheros.reflex

import com.aetheros.common.Bounds

/**
 * Immutable snapshot of one accessibility node.
 *
 * A snapshot is a plain value tree: it holds no live [android.view.accessibility.AccessibilityNodeInfo]
 * references, so it can be hashed, compared, cached in the UI graph, and handed to other
 * modules without any recycle/lifetime hazards.
 */
data class UiNodeSnapshot(
    val text: String?,
    val contentDescription: String?,
    val className: String?,
    val viewId: String?,
    val bounds: Bounds,
    val clickable: Boolean,
    val visible: Boolean,
    val enabled: Boolean,
    val children: List<UiNodeSnapshot> = emptyList(),
    /** Form fields (FormBrain): editable text input. */
    val editable: Boolean = false,
    /** Password field: content is never read, filled, or stored. */
    val password: Boolean = false,
    val hintText: String? = null,
    /** Android InputType raw value, 0 when unknown. */
    val inputType: Int = 0,
) {
    /** Depth-first flattening of this subtree, self first. */
    fun flatten(): List<UiNodeSnapshot> {
        val out = ArrayList<UiNodeSnapshot>()
        val stack = ArrayList<UiNodeSnapshot>()
        stack.add(this)
        while (stack.isNotEmpty()) {
            val node = stack.removeAt(stack.lastIndex)
            out.add(node)
            // Push children reversed so traversal order matches document order.
            for (i in node.children.indices.reversed()) {
                stack.add(node.children[i])
            }
        }
        return out
    }
}

/**
 * One captured screen: which package, when, the node tree, its canonical
 * [ZobristHasher] hash, and how many nodes were captured (before canonicalization).
 */
data class ScreenSnapshot(
    val packageName: String,
    val timestampMs: Long,
    val root: UiNodeSnapshot?,
    val zobristHash: Long,
    val nodeCount: Int,
) {
    /**
     * All visible text on the screen (node text + content descriptions),
     * one entry per line, in document order. Blank entries are omitted.
     */
    fun allText(): String {
        val rootNode = root ?: return ""
        val sb = StringBuilder()
        for (node in rootNode.flatten()) {
            node.text?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(it)
            }
            node.contentDescription?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(it)
            }
        }
        return sb.toString()
    }
}
