package com.aetheros.reflex

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeIdentityTest {

    private fun node(
        text: String? = null,
        desc: String? = null,
        viewId: String? = null,
        className: String? = "android.widget.Button",
        bounds: Bounds = Bounds(100, 200, 300, 260),
        clickable: Boolean = true,
        visible: Boolean = true,
    ) = UiNodeSnapshot(
        text = text,
        contentDescription = desc,
        className = className,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        visible = visible,
        enabled = true,
    )

    @Test
    fun movedElementStillMatchesItself() {
        val identity = NodeIdentity.fromSnapshot(
            node(text = "Send", viewId = "app:id/send"),
        )
        // Same element, layout shifted far away (scroll settled late).
        val moved = node(
            text = "Send", viewId = "app:id/send",
            bounds = Bounds(100, 900, 300, 960),
        )
        val score = NodeIdentityMatcher.score(identity, moved)
        assertTrue("moved identity score $score", score >= 0.8f)
    }

    @Test
    fun differentElementAtOldCoordinatesDoesNotMatch() {
        val identity = NodeIdentity.fromSnapshot(
            node(text = "Send", viewId = "app:id/send"),
        )
        // A dialog slid in: different element now sits at the old spot.
        val impostor = node(
            text = "Delete", viewId = "app:id/delete",
            bounds = Bounds(100, 200, 300, 260),
        )
        val score = NodeIdentityMatcher.score(identity, impostor)
        assertTrue(
            "impostor at old coords score $score",
            score < NodeIdentityMatcher.MIN_MATCH_SCORE,
        )
    }

    @Test
    fun bestMatchPicksIdentityOverPosition() {
        val identity = NodeIdentity.fromSnapshot(
            node(text = "Send", viewId = "app:id/send"),
        )
        val impostor = node(
            text = "Delete", viewId = "app:id/delete",
            bounds = Bounds(100, 200, 300, 260),
        )
        val moved = node(
            text = "Send", viewId = "app:id/send",
            bounds = Bounds(100, 900, 300, 960),
        )
        val match = NodeIdentityMatcher.bestMatch(
            identity, listOf(impostor, moved),
        )
        assertEquals(moved, match?.first)
    }

    @Test
    fun bareIconWithoutIdentityNeverMatchesOnBoundsAlone() {
        val identity = NodeIdentity(
            viewId = null, text = null, contentDescription = null,
            className = null, bounds = Bounds(0, 0, 48, 48),
            clickable = true,
        )
        val sameSpot = node(
            text = null, className = null, bounds = Bounds(0, 0, 48, 48),
        )
        assertTrue(
            NodeIdentityMatcher.score(identity, sameSpot) <
                NodeIdentityMatcher.MIN_MATCH_SCORE,
        )
        assertNull(
            NodeIdentityMatcher.bestMatch(identity, listOf(sameSpot)),
        )
    }

    @Test
    fun labelOnlyIdentityMatchesByLabel() {
        val identity = NodeIdentity.fromLabel(
            "Ahmed", Bounds(0, 100, 400, 180), clickable = true,
        )
        val candidate = node(
            text = "Ahmed", className = null,
            bounds = Bounds(0, 300, 400, 380),
        )
        val match = NodeIdentityMatcher.bestMatch(
            identity, listOf(candidate),
        )
        assertEquals(candidate, match?.first)
    }

    @Test
    fun invisibleCandidateScoresZero() {
        val identity = NodeIdentity.fromSnapshot(node(text = "Send"))
        val hidden = node(text = "Send", visible = false)
        assertEquals(
            0f, NodeIdentityMatcher.score(identity, hidden), 0.001f,
        )
    }

    @Test
    fun smallerElementWinsTies() {
        val identity = NodeIdentity.fromLabel(
            "Send", Bounds(100, 200, 300, 260), clickable = true,
        )
        val container = node(
            text = "Send", bounds = Bounds(0, 0, 1080, 2400),
        )
        val button = node(
            text = "Send", bounds = Bounds(100, 200, 300, 260),
        )
        val match = NodeIdentityMatcher.bestMatch(
            identity, listOf(container, button),
        )
        assertEquals(button, match?.first)
    }
}
