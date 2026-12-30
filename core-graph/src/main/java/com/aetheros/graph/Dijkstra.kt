package com.aetheros.graph

import java.util.PriorityQueue

/**
 * In-memory view of a graph edge, decoupled from the Room entity so path
 * finding stays pure and unit-testable without Android.
 */
data class GraphEdge(
    val from: Long,
    val to: Long,
    val action: String,
    val weight: Double,
    val successCount: Int,
    val failureCount: Int,
)

/**
 * Shortest-path search over the UI graph.
 *
 * Effective traversal cost of an edge is its base [GraphEdge.weight] plus a
 * failure penalty of [FAILURE_PENALTY] per recorded failure, so unreliable
 * transitions are avoided in favour of proven ones even when their stored
 * weight looks similar.
 *
 * Edges with weight <= [BLOCKED_WEIGHT] (-100) are mistake-memory blocks:
 * they are ignored entirely and never appear in a returned path.
 */
object Dijkstra {

    /** Extra cost added per recorded failure of an edge. */
    const val FAILURE_PENALTY: Double = 0.5

    /** Floor for effective cost, keeping Dijkstra's non-negative invariant. */
    private const val MIN_COST: Double = 0.01

    fun effectiveCost(edge: GraphEdge): Double =
        (edge.weight + edge.failureCount * FAILURE_PENALTY).coerceAtLeast(MIN_COST)

    /**
     * Returns the lowest-cost sequence of edges from [start] to [goal],
     * an empty list when [start] == [goal], and an empty list when [goal]
     * is unreachable (including when every route uses a blocked edge).
     */
    fun shortestPath(edges: List<GraphEdge>, start: Long, goal: Long): List<GraphEdge> {
        if (start == goal) return emptyList()

        val adjacency = HashMap<Long, MutableList<GraphEdge>>()
        for (edge in edges) {
            if (edge.weight <= BLOCKED_WEIGHT) continue
            adjacency.getOrPut(edge.from) { mutableListOf() }.add(edge)
        }
        if (start !in adjacency) return emptyList()

        val dist = HashMap<Long, Double>()
        val previous = HashMap<Long, GraphEdge>()
        val visited = HashSet<Long>()
        val queue = PriorityQueue<Pair<Double, Long>>(compareBy { it.first })

        dist[start] = 0.0
        queue.add(0.0 to start)

        while (queue.isNotEmpty()) {
            val (cost, node) = queue.poll()
            if (!visited.add(node)) continue
            if (node == goal) break
            if (cost > (dist[node] ?: Double.POSITIVE_INFINITY)) continue

            for (edge in adjacency[node].orEmpty()) {
                if (edge.to in visited) continue
                val newCost = cost + effectiveCost(edge)
                if (newCost < (dist[edge.to] ?: Double.POSITIVE_INFINITY)) {
                    dist[edge.to] = newCost
                    previous[edge.to] = edge
                    queue.add(newCost to edge.to)
                }
            }
        }

        if (goal !in previous) return emptyList()

        val path = ArrayDeque<GraphEdge>()
        var cursor = goal
        while (cursor != start) {
            val edge = previous[cursor] ?: return emptyList()
            path.addFirst(edge)
            cursor = edge.from
        }
        return path.toList()
    }
}
