package com.aetheros.reflex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureEngineTest {

    @Test
    fun `bezier endpoints are exact and count is steps plus one`() {
        val points = GestureEngine.bezierPoints(10f, 20f, 110f, 220f, steps = 24)
        assertEquals(25, points.size)
        assertEquals(10f to 20f, points.first())
        assertEquals(110f to 220f, points.last())
    }

    @Test
    fun `bezier arcs off the straight line`() {
        // Horizontal swipe: perpendicular offset must push points off y=0.
        val points = GestureEngine.bezierPoints(0f, 0f, 400f, 0f, steps = 24)
        assertTrue(points.any { it.second > 1f })
        // x still progresses monotonically from start to end.
        assertTrue(points.zipWithNext().all { (a, b) -> b.first >= a.first })
    }

    @Test
    fun `bezier with one step is just the endpoints`() {
        val points = GestureEngine.bezierPoints(0f, 0f, 100f, 100f, steps = 1)
        assertEquals(listOf(0f to 0f, 100f to 100f), points)
    }
}
