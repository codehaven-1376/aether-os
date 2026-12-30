package com.aetheros.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DijkstraTest {

    private fun edge(
        from: Long,
        to: Long,
        action: String = "click:$from->$to",
        weight: Double = 1.0,
        successCount: Int = 1,
        failureCount: Int = 0,
    ) = GraphEdge(from, to, action, weight, successCount, failureCount)

    @Test
    fun `direct path returns the single edge`() {
        val direct = edge(1L, 2L)
        val path = Dijkstra.shortestPath(listOf(direct), start = 1L, goal = 2L)
        assertEquals(listOf(direct), path)
    }

    @Test
    fun `indirect cheaper path beats expensive direct edge`() {
        val direct = edge(1L, 3L, weight = 10.0)
        val hopA = edge(1L, 2L, weight = 1.0)
        val hopB = edge(2L, 3L, weight = 1.0)
        val path = Dijkstra.shortestPath(listOf(direct, hopA, hopB), start = 1L, goal = 3L)
        assertEquals(listOf(hopA, hopB), path)
    }

    @Test
    fun `failure penalty makes unreliable edge lose`() {
        // Same base weight, but the direct edge has failed 4 times:
        // effective cost 1.0 + 4 * 0.5 = 3.0, vs 1.0 + 1.0 via node 2.
        val unreliable = edge(1L, 3L, weight = 1.0, successCount = 1, failureCount = 4)
        val hopA = edge(1L, 2L, weight = 1.0)
        val hopB = edge(2L, 3L, weight = 1.0)
        val path = Dijkstra.shortestPath(listOf(unreliable, hopA, hopB), start = 1L, goal = 3L)
        assertEquals(listOf(hopA, hopB), path)
    }

    @Test
    fun `blocked edge is never used`() {
        val blocked = edge(1L, 2L, weight = BLOCKED_WEIGHT, successCount = 0, failureCount = 3)
        val hopA = edge(1L, 3L, weight = 2.0)
        val hopB = edge(3L, 2L, weight = 2.0)
        val path = Dijkstra.shortestPath(listOf(blocked, hopA, hopB), start = 1L, goal = 2L)
        assertEquals(listOf(hopA, hopB), path)
    }

    @Test
    fun `only blocked route means unreachable`() {
        val blocked = edge(1L, 2L, weight = BLOCKED_WEIGHT, successCount = 0, failureCount = 5)
        val path = Dijkstra.shortestPath(listOf(blocked), start = 1L, goal = 2L)
        assertTrue(path.isEmpty())
    }

    @Test
    fun `unreachable goal returns empty`() {
        val edges = listOf(edge(1L, 2L), edge(3L, 4L))
        assertTrue(Dijkstra.shortestPath(edges, start = 1L, goal = 4L).isEmpty())
        assertTrue(Dijkstra.shortestPath(emptyList(), start = 1L, goal = 2L).isEmpty())
    }

    @Test
    fun `start equals goal returns empty`() {
        val edges = listOf(edge(1L, 2L), edge(2L, 1L))
        assertTrue(Dijkstra.shortestPath(edges, start = 1L, goal = 1L).isEmpty())
    }

    @Test
    fun `multi hop path is returned in order`() {
        val a = edge(1L, 2L)
        val b = edge(2L, 3L)
        val c = edge(3L, 4L)
        val decoy = edge(1L, 4L, weight = 50.0)
        val path = Dijkstra.shortestPath(listOf(decoy, c, a, b), start = 1L, goal = 4L)
        assertEquals(listOf(a, b, c), path)
    }
}
