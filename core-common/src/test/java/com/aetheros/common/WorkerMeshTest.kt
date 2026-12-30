package com.aetheros.common

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WorkerMeshTest {

    @Test
    fun fiveThousandQueuedTasksCompleteOnBoundedWorkers() = runBlocking {
        val mesh = WorkerMesh(parallelism = 4, queueCapacityPerLane = 8192)
        try {
            val deferreds = (1..5000).map { i ->
                mesh.submit(Lane.NORMAL) { i }
            }
            val sum = withTimeout(30_000) { deferreds.awaitAll().sum() }
            assertEquals(5000 * 5001 / 2, sum)
            val metrics = mesh.metrics(Lane.NORMAL)
            assertEquals(5000L, metrics.submitted)
            assertEquals(5000L, metrics.completed)
            assertEquals(0L, metrics.dropped)
        } finally {
            mesh.close()
        }
    }

    @Test
    fun criticalRunsBeforeQueuedLow() = runBlocking {
        val mesh = WorkerMesh(parallelism = 1, queueCapacityPerLane = 64)
        try {
            val gate = CountDownLatch(1)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val first = mesh.submit(Lane.NORMAL) {
                gate.await(5, TimeUnit.SECONDS)
                order.add("first")
            }
            // Let the single worker pick up "first" and block on the gate.
            delay(150)
            val low = mesh.submit(Lane.LOW) { order.add("low") }
            val critical = mesh.submit(Lane.CRITICAL) { order.add("critical") }
            val high = mesh.submit(Lane.HIGH) { order.add("high") }
            gate.countDown()
            withTimeout(10_000) {
                first.await(); low.await(); critical.await(); high.await()
            }
            // CRITICAL pre-empts the parallelism gate via a spare
            // worker loop, then queued work drains in lane order.
            assertEquals(
                listOf("critical", "first", "high", "low"),
                order.toList(),
            )
        } finally {
            mesh.close()
        }
    }

    @Test
    fun lowLaneOverflowDropsInsteadOfBlocking() = runBlocking {
        val mesh = WorkerMesh(parallelism = 1, queueCapacityPerLane = 2)
        try {
            val gate = CountDownLatch(1)
            val running = mesh.submit(Lane.LOW) {
                gate.await(5, TimeUnit.SECONDS)
                "running"
            }
            delay(150) // worker dequeues "running", freeing its queue slot
            val queued1 = mesh.submit(Lane.LOW) { "q1" }
            val queued2 = mesh.submit(Lane.LOW) { "q2" }
            val overflow = mesh.submit(Lane.LOW) { "overflow" }
            try {
                withTimeout(5_000) { overflow.await() }
                fail("overflow LOW task should have been dropped")
            } catch (expected: WorkerDroppedException) {
                assertEquals(Lane.LOW, expected.lane)
            }
            assertEquals(1L, mesh.metrics(Lane.LOW).dropped)
            gate.countDown()
            withTimeout(10_000) {
                assertEquals("running", running.await())
                assertEquals("q1", queued1.await())
                assertEquals("q2", queued2.await())
            }
        } finally {
            mesh.close()
        }
    }

    @Test
    fun cancellingDeferredCancelsTaskBody() = runBlocking {
        val mesh = WorkerMesh(parallelism = 2, queueCapacityPerLane = 64)
        try {
            val cancelled = AtomicBoolean(false)
            val deferred = mesh.submit(Lane.HIGH) {
                try {
                    delay(60_000)
                    "never"
                } finally {
                    cancelled.set(true)
                }
            }
            delay(150)
            deferred.cancel()
            withTimeout(5_000) {
                while (!cancelled.get()) delay(10)
            }
            assertTrue(deferred.isCancelled)
        } finally {
            mesh.close()
        }
    }

    @Test
    fun mapParallelMergeOrderIsDeterministic() = runBlocking {
        val mesh = WorkerMesh(parallelism = 4, queueCapacityPerLane = 64)
        try {
            val items = (0 until 500).toList()
            val results = withTimeout(30_000) {
                mesh.mapParallel(items, Lane.HIGH) { i ->
                    // Uneven costs scramble completion order on purpose.
                    if (i % 7 == 0) delay(3)
                    i * 2
                }
            }
            assertEquals(items.map { it * 2 }, results)
        } finally {
            mesh.close()
        }
    }

    @Test
    fun pausedLowLaneWaitsThenResumes() = runBlocking {
        val mesh = WorkerMesh(parallelism = 2, queueCapacityPerLane = 64)
        try {
            mesh.applyGovernor(
                GovernorDecision(1, setOf(Lane.LOW), 0.5),
            )
            val ran = AtomicBoolean(false)
            val low = async {
                mesh.run(Lane.LOW) { ran.set(true) }
            }
            delay(200)
            assertTrue("LOW must stay queued while paused", !ran.get())
            // CRITICAL still runs while LOW is paused.
            withTimeout(5_000) { mesh.run(Lane.CRITICAL) { } }
            mesh.applyGovernor(GovernorDecision(2, emptySet(), 1.0))
            withTimeout(5_000) { low.await() }
            assertTrue(ran.get())
        } finally {
            mesh.close()
        }
    }
}
