package com.aetheros.common

import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Priority lanes for the worker mesh. Judge/action work must never wait
 * behind perception, perception never behind learning, and dream /
 * background work only runs when nothing else wants the phone.
 */
enum class Lane {
    /** Judge verdicts and the action itself. Pre-empts the parallelism gate. */
    CRITICAL,

    /** Perception: Smart Eye tiles, OCR fusion, packet encoding. */
    HIGH,

    /** Learning: graph updates, memory consolidation. */
    NORMAL,

    /** Dream/background: idle reflection. First to pause, first to drop. */
    LOW,
}

/** A queued task was dropped by backpressure policy (LOW lane overflow). */
class WorkerDroppedException(val lane: Lane) :
    Exception("worker task dropped by backpressure in lane $lane")

data class LaneMetrics(
    val submitted: Long,
    val completed: Long,
    val dropped: Long,
    val failed: Long,
    val totalRunMs: Long,
    val queuedNow: Int,
    val runningNow: Int,
)

/**
 * Thousands of lightweight virtual workers over a bounded thread pool.
 *
 * Owner order: prepare for crore-scale bytes (10,000,000+) with
 * thousands of workers. Thousands of *threads* would kill the phone;
 * thousands of queued coroutine workers over [parallelism] real worker
 * loops (default: CPU cores) do not. Tasks are coroutines: a queued
 * task costs a small object, not a stack.
 *
 * Shape:
 *  - [parallelism] worker loops pull from four priority lane queues,
 *    highest lane first, FIFO inside a lane.
 *  - Bounded queues with backpressure: CRITICAL/HIGH/NORMAL submitters
 *    suspend when their lane queue is full (work is never silently
 *    lost); LOW submitters are dropped immediately (dream work is
 *    expendable) and the returned [Deferred] fails with
 *    [WorkerDroppedException].
 *  - [mapParallel] splits work with dynamic chunking (workers pull the
 *    next chunk when free — work-stealing-ish load balance for uneven
 *    tile costs) and merges results in input order, so output is
 *    deterministic regardless of completion order.
 *  - Thermal/battery policy ([ThermalPolicy]) can shrink effective
 *    parallelism and pause lanes at runtime via [applyGovernor];
 *    CRITICAL always runs.
 *  - Cancelling the returned [Deferred] cancels the task body.
 *
 * Do not submit to this mesh and await from inside a mesh task on the
 * same lane set without headroom: nested fan-out belongs in
 * [mapParallel] chunks, not recursive submits.
 */
class WorkerMesh(
    val parallelism: Int = Runtime.getRuntime().availableProcessors()
        .coerceIn(2, 16),
    val queueCapacityPerLane: Int = 16_384,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : Closeable {

    init {
        require(parallelism >= 1) { "parallelism must be >= 1" }
        require(queueCapacityPerLane >= 1) { "queue capacity must be >= 1" }
    }

    private class Task<T>(
        val lane: Lane,
        val block: suspend () -> T,
        val deferred: CompletableDeferred<T>,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val queues: Map<Lane, ArrayDeque<Task<*>>> =
        Lane.entries.associateWith { ArrayDeque() }
    private val permits: Map<Lane, Semaphore> =
        Lane.entries.associateWith { Semaphore(queueCapacityPerLane) }
    private var signal = CompletableDeferred<Unit>()

    @Volatile
    private var effectiveParallelism: Int = parallelism

    @Volatile
    private var pausedLanes: Set<Lane> = emptySet()

    @Volatile
    private var closed = false

    private val running = AtomicInteger(0)
    private val runningByLane: Map<Lane, AtomicInteger> =
        Lane.entries.associateWith { AtomicInteger(0) }
    private val submitted: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }
    private val completed: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }
    private val dropped: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }
    private val failed: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }
    private val totalRunMs: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }

    init {
        // Spare loops beyond [parallelism]: the effective-parallelism
        // gate limits how many non-CRITICAL tasks run at once, and the
        // spares guarantee a free loop exists to pick up a CRITICAL
        // judge task immediately even when every core is busy.
        repeat(parallelism + SPARE_WORKER_LOOPS) {
            scope.launch { workerLoop() }
        }
    }

    /**
     * Queue [block] on [lane]. Suspends only for backpressure on
     * CRITICAL/HIGH/NORMAL when the lane queue is full; LOW never
     * suspends the caller — overflow completes the returned deferred
     * exceptionally with [WorkerDroppedException].
     */
    suspend fun <T> submit(
        lane: Lane,
        block: suspend () -> T,
    ): Deferred<T> {
        check(!closed) { "WorkerMesh is closed" }
        submitted.getValue(lane).incrementAndGet()
        val deferred = CompletableDeferred<T>()
        val permit = permits.getValue(lane)
        if (lane == Lane.LOW) {
            if (!permit.tryAcquire()) {
                dropped.getValue(lane).incrementAndGet()
                deferred.completeExceptionally(WorkerDroppedException(lane))
                return deferred
            }
        } else {
            try {
                permit.acquire()
            } catch (e: CancellationException) {
                dropped.getValue(lane).incrementAndGet()
                throw e
            }
        }
        synchronized(lock) {
            queues.getValue(lane).addLast(Task(lane, block, deferred))
            notifyLocked()
        }
        return deferred
    }

    /** Submit and await. Convenience for one-off critical work. */
    suspend fun <T> run(lane: Lane, block: suspend () -> T): T =
        submit(lane, block).await()

    /**
     * Parallel map with dynamic chunking and deterministic merge:
     * result[i] is always transform(items[i]), whatever order workers
     * finished in. Cancelling the caller cancels the chunk workers.
     */
    suspend fun <T, R> mapParallel(
        items: List<T>,
        lane: Lane = Lane.HIGH,
        transform: suspend (T) -> R,
    ): List<R> {
        if (items.isEmpty()) return emptyList()
        val results = arrayOfNulls<Any?>(items.size)
        val nextIndex = AtomicInteger(0)
        val workerCount = minOf(parallelism, items.size)
        val deferreds = ArrayList<Deferred<Unit>>(workerCount)
        try {
            repeat(workerCount) {
                deferreds.add(
                    submit(lane) {
                        while (true) {
                            val remaining = items.size - nextIndex.get()
                            if (remaining <= 0) break
                            // Dynamic chunk: big pulls early, fine pulls
                            // at the tail so one slow tile cannot strand
                            // a worker while others idle.
                            val chunk = maxOf(
                                1,
                                remaining / (workerCount * 8),
                            )
                            val start = nextIndex.getAndAdd(chunk)
                            if (start >= items.size) break
                            val end = minOf(items.size, start + chunk)
                            for (i in start until end) {
                                results[i] = transform(items[i])
                            }
                        }
                    },
                )
            }
            deferreds.forEach { it.await() }
        } catch (e: CancellationException) {
            deferreds.forEach { it.cancel() }
            throw e
        } catch (e: Exception) {
            deferreds.forEach { it.cancel() }
            throw e
        }
        @Suppress("UNCHECKED_CAST")
        return results.map { it as R }
    }

    /**
     * Apply a thermal/battery decision: shrink effective parallelism
     * and pause lanes. Running tasks finish; queued LOW work waits
     * instead of being dropped, so dream work resumes when cool.
     */
    fun applyGovernor(decision: GovernorDecision) {
        effectiveParallelism =
            decision.parallelism.coerceIn(1, parallelism)
        pausedLanes = decision.pausedLanes
        synchronized(lock) { notifyLocked() }
    }

    fun metrics(lane: Lane): LaneMetrics = LaneMetrics(
        submitted = submitted.getValue(lane).get(),
        completed = completed.getValue(lane).get(),
        dropped = dropped.getValue(lane).get(),
        failed = failed.getValue(lane).get(),
        totalRunMs = totalRunMs.getValue(lane).get(),
        queuedNow = synchronized(lock) { queues.getValue(lane).size },
        runningNow = runningByLane.getValue(lane).get(),
    )

    fun allMetrics(): Map<Lane, LaneMetrics> =
        Lane.entries.associateWith { metrics(it) }

    override fun close() {
        closed = true
        scope.cancel()
    }

    // -- worker loops -----------------------------------------------------

    private suspend fun workerLoop() {
        while (!closed) {
            val task = takeNext()
            if (task == null) {
                waitSignal()
                continue
            }
            execute(task)
        }
    }

    /**
     * Highest-priority runnable task, or null. CRITICAL bypasses the
     * effective-parallelism gate so a judge verdict never queues
     * behind perception work when the phone is hot.
     */
    private fun takeNext(): Task<*>? = synchronized(lock) {
        for (lane in Lane.entries) {
            if (lane in pausedLanes) continue
            val queue = queues.getValue(lane)
            if (queue.isEmpty()) continue
            if (lane != Lane.CRITICAL &&
                running.get() >= effectiveParallelism
            ) {
                continue
            }
            val task = queue.removeFirst()
            permits.getValue(lane).release()
            running.incrementAndGet()
            runningByLane.getValue(lane).incrementAndGet()
            return task
        }
        null
    }

    private suspend fun <T> execute(task: Task<T>) {
        val startedNs = System.nanoTime()
        val job = scope.async { task.block() }
        task.deferred.invokeOnCompletion { cause ->
            if (cause is CancellationException) job.cancel()
        }
        try {
            val result = job.await()
            completed.getValue(task.lane).incrementAndGet()
            task.deferred.complete(result)
        } catch (e: CancellationException) {
            dropped.getValue(task.lane).incrementAndGet()
            task.deferred.cancel(e)
        } catch (e: Exception) {
            failed.getValue(task.lane).incrementAndGet()
            task.deferred.completeExceptionally(e)
        } finally {
            totalRunMs.getValue(task.lane)
                .addAndGet((System.nanoTime() - startedNs) / 1_000_000)
            running.decrementAndGet()
            runningByLane.getValue(task.lane).decrementAndGet()
            synchronized(lock) { notifyLocked() }
        }
    }

    private fun notifyLocked() {
        val current = signal
        signal = CompletableDeferred()
        current.complete(Unit)
    }

    private companion object {
        const val SPARE_WORKER_LOOPS = 2
    }

    private suspend fun waitSignal() {
        val current = synchronized(lock) { signal }
        // Timeout is a missed-signal safety net, not the normal path.
        withTimeoutOrNull(50) { current.await() }
    }
}

/**
 * Process-wide mesh + byte governor. One mesh for the whole app so
 * lane priorities are global: a dream task can never starve a judge
 * verdict just because it was submitted from another module.
 */
object AetherWorkers {
    val mesh: WorkerMesh by lazy { WorkerMesh() }
    val bytes: ByteGovernor by lazy { ByteGovernor() }
}
