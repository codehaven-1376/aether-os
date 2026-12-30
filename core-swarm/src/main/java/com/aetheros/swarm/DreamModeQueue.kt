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
