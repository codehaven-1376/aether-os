package com.aetheros.swarm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class RateLimitQueueTest {

    @Test
    fun submit_retriesUntilSuccess() = runBlocking {
        val queue = RateLimitQueue(minIntervalMs = 1)
        var attempts = 0
        val result = queue.submit(maxRetries = 3) {
            attempts++
            if (attempts < 3) throw IllegalStateException("flaky")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
    }

    @Test
    fun dreamModeQueue_fifoAndClear() {
        val queue = InMemoryDreamModeQueue()
        queue.enqueue("first")
        queue.enqueue("  ")
        queue.enqueue("second")
        assertEquals(listOf("first", "second"), queue.pending())
        queue.clear()
        assertEquals(emptyList<String>(), queue.pending())
    }
}
