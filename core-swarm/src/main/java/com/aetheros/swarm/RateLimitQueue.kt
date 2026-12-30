package com.aetheros.swarm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialises calls to a rate-limited provider: at most one [submit] block
 * runs at a time, block starts are spaced at least [minIntervalMs] apart,
 * and failures retry with exponential backoff. This keeps free-tier keys
 * inside their request-per-minute limits instead of burning them on 429s.
 */
class RateLimitQueue(private val minIntervalMs: Long = 1000) {

    private val mutex = Mutex()
    private var lastStartNanos: Long = 0L

    /**
     * Runs [block], retrying on exception up to [maxRetries] extra times
     * with backoff of 1s, 2s, 4s, ... (capped at 30s, and never shorter
     * than [minIntervalMs]). The final exception is rethrown.
     * [CancellationException] is never retried.
     */
    suspend fun <T> submit(maxRetries: Int = 3, block: suspend () -> T): T =
        mutex.withLock {
            val retries = maxOf(0, maxRetries)
            var attempt = 0
            var result: T? = null
            var completed = false
            while (!completed) {
                waitForInterval()
                lastStartNanos = System.nanoTime()
                try {
                    result = block()
                    completed = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (attempt >= retries) throw e
                    val backoffMs = minOf(MAX_BACKOFF_MS, BASE_BACKOFF_MS shl attempt)
                    delay(maxOf(backoffMs, minIntervalMs))
                    attempt++
                }
            }
            @Suppress("UNCHECKED_CAST")
            result as T
        }

    private suspend fun waitForInterval() {
        if (minIntervalMs <= 0 || lastStartNanos == 0L) return
        val elapsedMs = (System.nanoTime() - lastStartNanos) / 1_000_000L
        val remainingMs = minIntervalMs - elapsedMs
        if (remainingMs > 0) delay(remainingMs)
    }

    private companion object {
        const val BASE_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
    }
}
