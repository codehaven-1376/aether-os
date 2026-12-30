package com.aetheros.common

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** A single payload exceeded the in-flight cap; it must be chunked. */
class ByteBudgetException(message: String) : Exception(message)

data class ByteLaneMetrics(
    val bytesIn: Long,
    val bytesOut: Long,
    val throttledWaits: Long,
)

/**
 * Byte governor: crore-scale readiness (1 crore = 10,000,000 bytes).
 *
 * Owner order: if thousands of bytes become crores of bytes, the app
 * must already be prepared. Three defences, all lane-aware:
 *
 *  1. Token-bucket rate budget per [Lane] — a flood on LOW (dream /
 *     background sync) can never consume the byte budget of CRITICAL
 *     judge/action traffic. [acquire] suspends until budget allows;
 *     oversize requests are consumed in burst-sized slices so a
 *     crore-byte payload streams instead of deadlocking.
 *  2. In-flight memory cap — [withInFlight] queues work while too
 *     many bytes are already being processed, and rejects a single
 *     payload bigger than the cap outright: chunk it (see
 *     [processStream]) instead of holding crores of bytes in one
 *     allocation.
 *  3. Chunked streaming + gzip hook — payloads move in <=64 KB
 *     chunks; machine packets compress before they travel.
 *
 * Metrics count bytes in/out per lane so crore-scale flow is visible
 * in audit logs, not guessed.
 */
class ByteGovernor(
    val maxInFlightBytes: Long = DEFAULT_MAX_IN_FLIGHT_BYTES,
    ratesBytesPerSecond: Map<Lane, Long> = DEFAULT_RATES,
    private val burstSeconds: Double = 1.0,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    init {
        require(maxInFlightBytes > 0) { "in-flight cap must be positive" }
    }

    private class Bucket(
        val ratePerSecond: Long,
        val burstBytes: Double,
    ) {
        var tokens: Double = burstBytes
        var lastRefillMs: Long = -1L
    }

    private val lock = Any()
    private val buckets: Map<Lane, Bucket> = Lane.entries.associateWith { lane ->
        val rate = ratesBytesPerSecond[lane] ?: DEFAULT_RATES.getValue(lane)
        Bucket(rate, rate * burstSeconds)
    }

    @Volatile
    private var rateScale: Double = 1.0

    private var inFlightBytes: Long = 0L
    private var inFlightSignal = CompletableDeferred<Unit>()

    private val bytesIn: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }
    private val bytesOut: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }
    private val throttledWaits: Map<Lane, AtomicLong> =
        Lane.entries.associateWith { AtomicLong(0) }

    /** Thermal/battery hook: scale every lane's rate (0.1..1.0). */
    fun applyRateScale(scale: Double) {
        rateScale = scale.coerceIn(0.1, 1.0)
    }

    /**
     * Wait until [bytes] of budget is available on [lane], then spend
     * it. Requests larger than the burst are spent slice by slice, so
     * a crore-byte stream throttles smoothly instead of never fitting.
     */
    suspend fun acquire(lane: Lane, bytes: Long) {
        require(bytes >= 0) { "bytes must be >= 0" }
        var remaining = bytes
        while (remaining > 0) {
            val slice = minOf(remaining, burstCap(lane))
            val waitMs = synchronized(lock) {
                val bucket = buckets.getValue(lane)
                refill(bucket)
                if (bucket.tokens >= slice) {
                    bucket.tokens -= slice
                    0L
                } else {
                    val deficit = slice - bucket.tokens
                    val rate = effectiveRate(bucket)
                    if (rate <= 0) 1_000L
                    else (deficit * 1_000.0 / rate).toLong().coerceAtLeast(1)
                }
            }
            if (waitMs == 0L) {
                remaining -= slice
            } else {
                throttledWaits.getValue(lane).incrementAndGet()
                delay(waitMs)
            }
        }
        bytesIn.getValue(lane).addAndGet(bytes)
    }

    /** Non-suspending budget check-and-spend. */
    fun tryAcquire(lane: Lane, bytes: Long): Boolean {
        if (bytes < 0) return false
        val spent = synchronized(lock) {
            val bucket = buckets.getValue(lane)
            refill(bucket)
            if (bucket.tokens >= bytes) {
                bucket.tokens -= bytes
                true
            } else {
                false
            }
        }
        if (spent) bytesIn.getValue(lane).addAndGet(bytes)
        return spent
    }

    fun recordOut(lane: Lane, bytes: Long) {
        if (bytes > 0) bytesOut.getValue(lane).addAndGet(bytes)
    }

    /**
     * Run [block] holding [bytes] of the in-flight memory cap. Queues
     * (suspends) while the cap is full; a payload bigger than the cap
     * itself is rejected with [ByteBudgetException] — chunk it with
     * [processStream] rather than allocating crores at once.
     */
    suspend fun <T> withInFlight(
        lane: Lane,
        bytes: Long,
        block: suspend () -> T,
    ): T {
        require(bytes >= 0) { "bytes must be >= 0" }
        if (bytes > maxInFlightBytes) {
            throw ByteBudgetException(
                "payload $bytes B exceeds in-flight cap " +
                    "$maxInFlightBytes B; stream it in chunks",
            )
        }
        while (true) {
            val signal = synchronized(lock) {
                if (inFlightBytes + bytes <= maxInFlightBytes) {
                    inFlightBytes += bytes
                    null
                } else {
                    inFlightSignal
                }
            }
            if (signal == null) break
            throttledWaits.getValue(lane).incrementAndGet()
            withTimeoutOrNull(50) { signal.await() }
        }
        try {
            return block()
        } finally {
            synchronized(lock) {
                inFlightBytes -= bytes
                val current = inFlightSignal
                inFlightSignal = CompletableDeferred()
                current.complete(Unit)
            }
        }
    }

    fun inFlightNow(): Long = synchronized(lock) { inFlightBytes }

    /**
     * Stream [input] in <=[maxChunkBytes] chunks: rate budget and
     * in-flight cap are honoured per chunk, so a crore-byte payload
     * never exists as one allocation. Returns total bytes processed.
     */
    suspend fun processStream(
        lane: Lane,
        input: InputStream,
        maxChunkBytes: Int = MAX_CHUNK_BYTES,
        handler: suspend (ByteArray) -> Unit,
    ): Long {
        require(maxChunkBytes in 1..MAX_CHUNK_BYTES) {
            "chunk must be 1..$MAX_CHUNK_BYTES"
        }
        val buffer = ByteArray(maxChunkBytes)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            val chunk = buffer.copyOf(read)
            acquire(lane, read.toLong())
            withInFlight(lane, read.toLong()) { handler(chunk) }
            recordOut(lane, read.toLong())
            total += read
        }
        return total
    }

    fun metrics(lane: Lane): ByteLaneMetrics = ByteLaneMetrics(
        bytesIn = bytesIn.getValue(lane).get(),
        bytesOut = bytesOut.getValue(lane).get(),
        throttledWaits = throttledWaits.getValue(lane).get(),
    )

    fun allMetrics(): Map<Lane, ByteLaneMetrics> =
        Lane.entries.associateWith { metrics(it) }

    // -- internals --------------------------------------------------------

    private fun burstCap(lane: Lane): Long =
        buckets.getValue(lane).burstBytes.toLong().coerceAtLeast(1)

    private fun effectiveRate(bucket: Bucket): Double =
        bucket.ratePerSecond * rateScale

    /** Caller holds [lock]. */
    private fun refill(bucket: Bucket) {
        val now = nowMs()
        if (bucket.lastRefillMs < 0) {
            bucket.lastRefillMs = now
            return
        }
        val elapsedMs = now - bucket.lastRefillMs
        if (elapsedMs <= 0) return
        bucket.lastRefillMs = now
        bucket.tokens = minOf(
            bucket.burstBytes,
            bucket.tokens + effectiveRate(bucket) * elapsedMs / 1_000.0,
        )
    }

    companion object {
        /** 1 crore = 10,000,000 bytes. The scale this governor is for. */
        const val CRORE_BYTES: Long = 10_000_000L

        const val MAX_CHUNK_BYTES: Int = 64 * 1024

        /** 32 MB in flight: crores may flow, never sit in one heap blob. */
        const val DEFAULT_MAX_IN_FLIGHT_BYTES: Long = 32L * 1024 * 1024

        val DEFAULT_RATES: Map<Lane, Long> = mapOf(
            Lane.CRITICAL to 64L * 1024 * 1024,
            Lane.HIGH to 32L * 1024 * 1024,
            Lane.NORMAL to 8L * 1024 * 1024,
            Lane.LOW to 1L * 1024 * 1024,
        )

        /** Split [data] into <=[maxChunkBytes] copies, in order. */
        fun chunk(
            data: ByteArray,
            maxChunkBytes: Int = MAX_CHUNK_BYTES,
        ): List<ByteArray> {
            require(maxChunkBytes > 0) { "chunk size must be positive" }
            if (data.isEmpty()) return emptyList()
            val chunks = ArrayList<ByteArray>(
                (data.size + maxChunkBytes - 1) / maxChunkBytes,
            )
            var offset = 0
            while (offset < data.size) {
                val end = minOf(data.size, offset + maxChunkBytes)
                chunks.add(data.copyOfRange(offset, end))
                offset = end
            }
            return chunks
        }

        fun gzipCompress(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(data) }
            return out.toByteArray()
        }

        fun gzipDecompress(data: ByteArray): ByteArray =
            GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }

        /**
         * Compress only when it actually shrinks the payload (machine
         * packets usually do; already-dense bytes do not).
         * Returns bytes to send + whether they are gzipped.
         */
        fun compressIfSmaller(data: ByteArray): Pair<ByteArray, Boolean> {
            if (data.size < 256) return data to false
            val compressed = gzipCompress(data)
            return if (compressed.size < data.size) {
                compressed to true
            } else {
                data to false
            }
        }
    }
}
