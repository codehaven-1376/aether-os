package com.aetheros.common

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ByteGovernorTest {

    @Test
    fun tokenBucketBudgetEnforcedPerLane() = runBlocking {
        val governor = ByteGovernor(
            ratesBytesPerSecond = mapOf(
                Lane.CRITICAL to 1_000_000,
                Lane.HIGH to 1_000,
                Lane.NORMAL to 1_000,
                Lane.LOW to 1_000,
            ),
        )
        // Burst (1s of budget) is instant.
        governor.acquire(Lane.HIGH, 1_000)
        assertFalse(
            "budget spent, tryAcquire must fail",
            governor.tryAcquire(Lane.HIGH, 1),
        )
        // Other lanes keep their own budget: LOW flood cannot starve HIGH.
        assertTrue(governor.tryAcquire(Lane.LOW, 500))
        // Next 200 bytes at 1000 B/s must wait roughly 200ms.
        val started = System.currentTimeMillis()
        withTimeout(5_000) { governor.acquire(Lane.HIGH, 200) }
        val waited = System.currentTimeMillis() - started
        assertTrue("waited ${waited}ms, budget not enforced", waited >= 100)
        assertEquals(1_200L, governor.metrics(Lane.HIGH).bytesIn)
    }

    @Test
    fun croreByteRequestStreamsInSlicesNotDeadlock() = runBlocking {
        // 100 MB/s lane: a full crore (10,000,000 B) fits the burst and
        // must be spendable in slices without ever exceeding it.
        val governor = ByteGovernor(
            ratesBytesPerSecond = Lane.entries.associateWith {
                100L * 1024 * 1024
            },
        )
        withTimeout(10_000) {
            governor.acquire(Lane.HIGH, ByteGovernor.CRORE_BYTES)
        }
        assertEquals(
            ByteGovernor.CRORE_BYTES,
            governor.metrics(Lane.HIGH).bytesIn,
        )
    }

    @Test
    fun chunkingRoundTrip() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        val chunks = ByteGovernor.chunk(data)
        assertTrue(chunks.all { it.size <= ByteGovernor.MAX_CHUNK_BYTES })
        assertEquals(
            (200_000 + ByteGovernor.MAX_CHUNK_BYTES - 1) /
                ByteGovernor.MAX_CHUNK_BYTES,
            chunks.size,
        )
        val joined = ByteArrayOutputStream()
        chunks.forEach { joined.write(it) }
        assertArrayEquals(data, joined.toByteArray())
        assertTrue(ByteGovernor.chunk(ByteArray(0)).isEmpty())
    }

    @Test
    fun processStreamChunksAndCounts() = runBlocking {
        val governor = ByteGovernor()
        val data = ByteArray(150_000) { (it % 97).toByte() }
        val out = ByteArrayOutputStream()
        var maxChunk = 0
        val total = withTimeout(10_000) {
            governor.processStream(
                Lane.NORMAL,
                ByteArrayInputStream(data),
            ) { chunk ->
                maxChunk = maxOf(maxChunk, chunk.size)
                out.write(chunk)
            }
        }
        assertEquals(data.size.toLong(), total)
        assertTrue(maxChunk <= ByteGovernor.MAX_CHUNK_BYTES)
        assertArrayEquals(data, out.toByteArray())
        assertEquals(data.size.toLong(), governor.metrics(Lane.NORMAL).bytesOut)
    }

    @Test
    fun inFlightCapQueuesAndRejectsOversize() = runBlocking {
        val governor = ByteGovernor(maxInFlightBytes = 1_000)
        // Oversize single payload: rejected, must be chunked.
        try {
            governor.withInFlight(Lane.HIGH, 1_001) { }
            fail("oversize payload should be rejected")
        } catch (expected: ByteBudgetException) {
            // expected
        }
        // Two 600 B holders cannot overlap under a 1000 B cap.
        val order = mutableListOf<String>()
        val first = async {
            governor.withInFlight(Lane.HIGH, 600) {
                delay(150)
                synchronized(order) { order.add("first") }
            }
        }
        delay(50)
        val second = async {
            governor.withInFlight(Lane.HIGH, 600) {
                synchronized(order) { order.add("second") }
            }
        }
        withTimeout(5_000) { first.await(); second.await() }
        assertEquals(listOf("first", "second"), synchronized(order) {
            order.toList()
        })
        assertEquals(0L, governor.inFlightNow())
    }

    @Test
    fun gzipRoundTripAndCompressIfSmaller() {
        val repetitive = ByteArray(50_000) { 'a'.code.toByte() }
        val (packed, wasGzipped) = ByteGovernor.compressIfSmaller(repetitive)
        assertTrue(wasGzipped)
        assertTrue(packed.size < repetitive.size / 10)
        assertArrayEquals(repetitive, ByteGovernor.gzipDecompress(packed))

        val tiny = byteArrayOf(1, 2, 3)
        val (same, tinyGzipped) = ByteGovernor.compressIfSmaller(tiny)
        assertFalse(tinyGzipped)
        assertArrayEquals(tiny, same)
    }
}
