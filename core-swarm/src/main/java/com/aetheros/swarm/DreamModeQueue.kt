package com.aetheros.swarm

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Queue of background "dream mode" tasks (idle-time reflection, memory
 * consolidation prompts, etc.) waiting to be run against the swarm.
 *
 * This module only defines the queue contract and an in-memory
 * implementation. Actual scheduling — running tasks while the device is
 * idle/charging via WorkManager — belongs to the app module, which will
 * drain [pending] and [clear] it; that wiring is intentionally not here.
 */
interface DreamModeQueue {
    /** Adds [task] to the back of the queue. Blank tasks are ignored. */
    fun enqueue(task: String)

    /** Snapshot of queued tasks in FIFO order. */
    fun pending(): List<String>

    /** Drops every queued task. */
    fun clear()
}

/** Thread-safe in-memory [DreamModeQueue]; contents die with the process. */
class InMemoryDreamModeQueue : DreamModeQueue {

    private val tasks = CopyOnWriteArrayList<String>()

    override fun enqueue(task: String) {
        val trimmed = task.trim()
        if (trimmed.isNotEmpty()) {
            tasks.add(trimmed)
        }
    }

    override fun pending(): List<String> = tasks.toList()

    override fun clear() {
        tasks.clear()
    }
}

/**
 * Drain queued dream tasks on the worker mesh LOW lane: background
 * learning/reflection runs only when judge/perception lanes are idle,
 * pauses automatically when the phone is hot, and overflow drops
 * instead of blocking anything important. Returns how many tasks
 * actually ran; dropped/failed tasks are counted out, never retried
 * silently. The queue is cleared up front so a crash mid-drain does
 * not replay stale dreams forever.
 */
suspend fun DreamModeQueue.drainOnLowLane(
    mesh: com.aetheros.common.WorkerMesh,
    handler: suspend (String) -> Unit,
): Int {
    val tasks = pending()
    clear()
    if (tasks.isEmpty()) return 0
    val deferreds = tasks.map { task ->
        mesh.submit(com.aetheros.common.Lane.LOW) { handler(task) }
    }
    var ran = 0
    for (deferred in deferreds) {
        try {
            deferred.await()
            ran++
        } catch (e: com.aetheros.common.WorkerDroppedException) {
            // Dream work is expendable by design.
        } catch (e: kotlinx.coroutines.CancellationException) {
            deferreds.forEach { it.cancel() }
            throw e
        } catch (e: Exception) {
            // One failed dream must not stop the rest.
        }
    }
    return ran
}
