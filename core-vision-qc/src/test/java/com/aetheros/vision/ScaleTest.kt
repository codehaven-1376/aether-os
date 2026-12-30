package com.aetheros.vision

import com.aetheros.common.Bounds
import com.aetheros.common.ByteGovernor
import com.aetheros.common.Lane
import com.aetheros.common.WorkerMesh
import kotlin.math.sqrt
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lacs-of-positions scale proof (owner question 2026-12-30): crore
 * bytes distributed in chunks must not crash the app, and a task over
 * 100,000 positions must stay fast. Seeded, no sleeps, generous time
 * bounds — these assert shape and correctness, device numbers come
 * from the phone.
 */
class ScaleTest {

    private fun element(
        text: String,
        left: Int,
        top: Int,
        source: EyeSource = EyeSource.TREE,
        confidence: Float = 1.0f,
    ) = EyeElement(
        text,
        Bounds(left, top, left + 40, top + 20),
        source,
        confidence,
        clickable = true,
    )

    // SpatialIndex ----------------------------------------------------

    @Test
    fun spatialIndexInsertUpdateRemoveAndQueriesMatchBruteForce() {
        val random = Random(7)
        val positions = (0 until 2_000).map { id ->
            val x = random.nextInt(0, 960)
            val y = random.nextInt(0, 960)
            IndexedPosition(
                id.toLong(),
                Bounds(x, y, x + random.nextInt(5, 45), y + random.nextInt(5, 45)),
                id,
            )
        }
        val index = SpatialIndex<Int>(cellSizePerMille = 50)
        positions.forEach { index.insert(it) }
        assertEquals(2_000, index.size)

        // Update moves one position; remove deletes another.
        val moved = positions[10].copy(bounds = Bounds(900, 900, 940, 940))
        index.update(moved.id, moved.bounds, moved.value)
        assertTrue(index.remove(11L))
        val current = positions
            .filter { it.id != 11L }
            .map { if (it.id == moved.id) moved else it }

        repeat(50) {
            val x = random.nextInt(0, 1000)
            val y = random.nextInt(0, 1000)
            val brutePoint = current
                .filter {
                    x in it.bounds.left until it.bounds.right &&
                        y in it.bounds.top until it.bounds.bottom
                }
                .sortedBy { it.id }
                .map { it.id }
            assertEquals(brutePoint, index.atPoint(x, y).map { it.id })

            val rect = Bounds(x, y, minOf(1000, x + 120), minOf(1000, y + 120))
            val bruteRect = current
                .filter {
                    minOf(it.bounds.right, rect.right) >
                        maxOf(it.bounds.left, rect.left) &&
                        minOf(it.bounds.bottom, rect.bottom) >
                        maxOf(it.bounds.top, rect.top)
                }
                .sortedBy { it.id }
                .map { it.id }
            assertEquals(bruteRect, index.inRect(rect).map { it.id })

            assertEquals(
                bruteNearest(current, x, y, 5),
                index.nearest(x, y, 5).map { it.id },
            )
        }
    }

    @Test
    fun spatialIndex100kPositionsBuildAnd1000NearestQueries() {
        val random = Random(42)
        val positions = (0 until 100_000).map { id ->
            val x = random.nextInt(0, 980)
            val y = random.nextInt(0, 980)
            IndexedPosition(
                id.toLong(),
                Bounds(x, y, x + 20, y + 20),
                id,
            )
        }
        val started = System.currentTimeMillis()
        val index = SpatialIndex<Int>(
            SpatialIndex.adaptiveCellSize(positions.size),
        )
        positions.forEach { index.insert(it) }
        assertEquals(100_000, index.size)

        var answered = 0
        repeat(1_000) { query ->
            val x = random.nextInt(0, 1000)
            val y = random.nextInt(0, 1000)
            val nearest = index.nearest(x, y, 5)
            assertEquals(5, nearest.size)
            answered++
            if (query % 40 == 0) {
                assertEquals(
                    bruteNearest(positions, x, y, 5),
                    nearest.map { it.id },
                )
            }
        }
        val elapsed = System.currentTimeMillis() - started
        assertEquals(1_000, answered)
        assertTrue(
            "100k build + 1000 nearest took ${elapsed}ms",
            elapsed < 20_000,
        )
    }

    private fun bruteNearest(
        positions: List<IndexedPosition<Int>>,
        x: Int,
        y: Int,
        k: Int,
    ): List<Long> = positions
        .sortedWith(
            compareBy<IndexedPosition<Int>> { position ->
                val dx = (position.bounds.left + position.bounds.right) / 2.0 - x
                val dy = (position.bounds.top + position.bounds.bottom) / 2.0 - y
                sqrt(dx * dx + dy * dy)
            }.thenBy { it.id },
        )
        .take(k)
        .map { it.id }

    // Grounding scale -------------------------------------------------

    @Test
    fun groundingIndexMatchesBruteForce() {
        val words = listOf(
            "inbox", "settings", "profile", "search", "send", "cancel",
            "photo", "video", "chat", "call", "home", "back",
        )
        val elements = (0 until 1_000).map { i ->
            element(
                "${words[i % words.size]} ${words[(i / words.size) % words.size]} $i",
                left = (i % 20) * 50,
                top = (i / 20) * 40,
            )
        }
        val index = GroundingIndex(elements, 1000, 2000)
        for (query in listOf(
            "send", "settings wala", "photo chat", "zqxwv kjjh", "inbox 12",
        )) {
            val brute = EyeGrounding.resolve(query, elements)
            val fast = index.resolve(query)
            assertEquals(query, brute.element?.text, fast.element?.text)
            assertEquals(query, brute.needsClarification, fast.needsClarification)
            assertEquals(query, brute.score, fast.score, 0.001f)
            assertEquals(query, brute.secondScore, fast.secondScore, 0.001f)
            assertEquals(
                query,
                brute.candidates.map { it.text },
                fast.candidates.map { it.text },
            )
            assertTrue(
                "prefilter scored ${fast.candidateCount} of 1000",
                fast.candidateCount < elements.size,
            )
        }
    }

    @Test
    fun grounding100kElementsFindsTargetWithoutScoringAll() = runBlocking {
        val elements = (0 until 100_000).map { i ->
            if (i == 77_777) {
                element("Zebra Quantum Send", 500, 500)
            } else {
                element(
                    "Item $i category ${i % 100}",
                    left = (i % 100) * 10,
                    top = (i / 100) * 10,
                )
            }
        }
        val mesh = WorkerMesh(parallelism = 4, queueCapacityPerLane = 256)
        try {
            val started = System.currentTimeMillis()
            val index = GroundingIndex.buildParallel(
                elements, mesh, screenWidth = 1000, screenHeight = 1000,
            )
            val result = index.resolve("zebra quantum send")
            val elapsed = System.currentTimeMillis() - started
            assertEquals("Zebra Quantum Send", result.element?.text)
            assertTrue(
                "scored ${result.candidateCount} of 100000 candidates",
                result.candidateCount < 5_000,
            )
            assertTrue(
                "100k grounding build+resolve took ${elapsed}ms",
                elapsed < 20_000,
            )
        } finally {
            mesh.close()
        }
    }

    // Parallel fusion / delta / packet --------------------------------

    @Test
    fun parallelFusionAndDeltaMatchSequentialAtScale() = runBlocking {
        val tree = (0 until 2_000).map { i ->
            element("Node $i", (i % 50) * 20, (i / 50) * 30)
        }
        val ocr = (0 until 2_000).map { i ->
            if (i % 2 == 0) {
                // Overlapping duplicate of a tree node.
                element(
                    "Node $i", (i % 50) * 20 + 2, (i / 50) * 30 + 1,
                    EyeSource.OCR, 0.9f,
                )
            } else {
                element(
                    "Canvas $i", (i % 50) * 20, 5_000 + (i / 50) * 30,
                    EyeSource.OCR, 0.8f,
                )
            }
        }
        val mesh = WorkerMesh(parallelism = 4, queueCapacityPerLane = 256)
        try {
            assertEquals(
                EyeFusion.fuse(tree, ocr),
                EyeFusion.fuseParallel(tree, ocr, mesh),
            )

            val before = EyeFrame("com.example", 0L, tree, 0L)
            val after = EyeFrame(
                "com.example", 1L,
                tree.drop(100).map {
                    if (it.text == "Node 500") {
                        it.copy(bounds = Bounds(0, 9_000, 40, 9_020))
                    } else {
                        it
                    }
                } + element("Fresh", 0, 9_500),
                1L,
            )
            assertEquals(
                EyeDelta.diff(before, after),
                EyeDelta.diffParallel(before, after, mesh),
            )
        } finally {
            mesh.close()
        }
    }

    // Streaming crore bytes -------------------------------------------

    @Test
    fun encodeStreamRoundTripsSmallFrame() = runBlocking {
        val elements = (0 until 600).map { i ->
            element("Stream item $i", (i % 20) * 50, (i / 20) * 30)
        }
        val chunks = ArrayList<ByteArray>()
        val governor = ByteGovernor(
            ratesBytesPerSecond = Lane.entries.associateWith {
                100L * 1024 * 1024
            },
        )
        val total = ScenePacket.encodeStream(
            elements = elements.asSequence(),
            packageName = "com.example.app",
            timestampMs = 99L,
            screenHash = 7L,
            screenWidth = 1000,
            screenHeight = 1000,
            governor = governor,
            maxChunkBytes = 4_096,
        ) { chunk -> chunks.add(chunk) }
        assertTrue(chunks.all { it.size <= 4_096 })
        assertEquals(total, chunks.sumOf { it.size }.toLong())
        val joined = ByteArray(total.toInt())
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(joined, offset)
            offset += chunk.size
        }
        val decoded = ScenePacket.decodeStream(joined)
        assertEquals("com.example.app", decoded.packageName)
        assertEquals(elements.size, decoded.elements.size)
        assertEquals("Stream item 599", decoded.elements.last().text)
    }

    @Test
    fun encodeStreamCroreBytesInChunksWithoutHoldingAll() = runBlocking {
        // Lazily generated: neither the element list nor the packet
        // ever exists whole. Sink counts and discards.
        val elements = sequence {
            for (i in 0 until 120_000) {
                yield(
                    element(
                        "Position $i " + "x".repeat(80),
                        left = i % 960,
                        top = (i / 960) % 960,
                    ),
                )
            }
        }
        val governor = ByteGovernor(
            ratesBytesPerSecond = Lane.entries.associateWith {
                100L * 1024 * 1024
            },
        )
        var chunks = 0
        var maxChunk = 0
        var received = 0L
        val total = ScenePacket.encodeStream(
            elements = elements,
            packageName = "com.example.app",
            timestampMs = 0L,
            screenHash = 0L,
            governor = governor,
        ) { chunk ->
            chunks++
            maxChunk = maxOf(maxChunk, chunk.size)
            received += chunk.size
        }
        assertTrue(
            "streamed $total bytes, expected at least one crore",
            total >= ByteGovernor.CRORE_BYTES,
        )
        assertEquals(total, received)
        assertTrue(
            "max chunk $maxChunk exceeds governor chunk cap",
            maxChunk <= ByteGovernor.MAX_CHUNK_BYTES,
        )
        assertTrue("expected many chunks, got $chunks", chunks >= 150)
        assertEquals(0L, governor.inFlightNow())
    }
}
