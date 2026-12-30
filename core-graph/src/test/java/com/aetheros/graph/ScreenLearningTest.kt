package com.aetheros.graph

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLearningTest {

    private class FakeStore : GraphStore {
        val screens = mutableMapOf<Long, ScreenEntity>()
        val edges = mutableListOf<EdgeEntity>()
        val versions = mutableMapOf<String, PackageVersionEntity>()
        private var nextId = 1L

        override suspend fun packageVersion(packageName: String) =
            versions[packageName]

        override suspend fun upsertPackageVersion(version: PackageVersionEntity) {
            versions[version.packageName] = version
        }

        override suspend fun screensForPackage(packageName: String) =
            screens.values.filter { it.packageName == packageName }

        override suspend fun screenByHash(hash: Long) = screens[hash]

        override suspend fun screenBySignature(
            packageName: String,
            signature: Long,
        ) = screens.values.firstOrNull {
            it.packageName == packageName && it.structuralSignature == signature
        }

        override suspend fun upsertScreen(screen: ScreenEntity) {
            screens[screen.screenHash] = screen
        }

        override suspend fun deleteScreensForPackage(packageName: String) {
            screens.values.removeAll { it.packageName == packageName }
        }

        override suspend fun deleteScreens(hashes: List<Long>) {
            hashes.forEach { screens.remove(it) }
        }

        override suspend fun edgesForPackage(packageName: String) =
            edges.filter { it.packageName == packageName }

        override suspend fun allEdges() = edges.toList()

        override suspend fun deleteEdgesForPackage(packageName: String) {
            edges.removeAll { it.packageName == packageName }
        }

        override suspend fun deleteEdgesTouching(hashes: List<Long>) {
            edges.removeAll { it.fromHash in hashes || it.toHash in hashes }
        }

        override suspend fun deleteEdges(ids: List<Long>) {
            edges.removeAll { it.id in ids }
        }

        override suspend fun insertEdge(edge: EdgeEntity): Long {
            val id = nextId++
            edges.add(edge.copy(id = id))
            return id
        }
    }

    private fun el(key: String, text: String = key, left: Int = 0) =
        ObservedElement(key, text, left, 0, left + 100, 50, clickable = true)

    private fun observed(
        hash: Long,
        version: Long = 1L,
        elements: List<ObservedElement>,
        now: Long = 1_000L,
    ) = ObservedScreen("com.app", version, "1.0", hash, elements, now)

    @Test
    fun versionMismatchPurgesScreensAndEdgesBeforeUse() = runBlocking {
        val store = FakeStore()
        val engine = ScreenLearningEngine(store)
        engine.observe(observed(10L, elements = listOf(el("a"), el("b"))))
        engine.observe(observed(11L, elements = listOf(el("c"))))
        store.insertEdge(
            EdgeEntity(
                fromHash = 10L, toHash = 11L, action = "tap:a",
                packageName = "com.app", versionCode = 1L,
                successCount = 5, failureCount = 0, weight = 0.5,
                lastUsedMs = 1_000L,
            ),
        )
        assertEquals(2, store.screens.size)
        assertEquals(1, store.edges.size)

        // App updated: memory from v1 must not be trusted or survive.
        val trust = engine.ensureVersion("com.app", 2L, "2.0", 2_000L)
        assertEquals(VersionTrust.PURGED_STALE, trust)
        assertTrue(store.screens.isEmpty())
        assertTrue(store.edges.isEmpty())
        assertFalse(engine.isTrustedKnownScreen("com.app", 2L, 10L))

        // Relearn fresh under v2.
        engine.observe(observed(10L, version = 2L, elements = listOf(el("a"))))
        assertEquals(1, store.screens.size)
        assertEquals(
            VersionTrust.TRUSTED,
            engine.ensureVersion("com.app", 2L, "2.0", 3_000L),
        )
    }

    @Test
    fun reconciliationAddsRemovesAndUpdatesInPlace() = runBlocking {
        val store = FakeStore()
        val engine = ScreenLearningEngine(store)
        engine.observe(
            observed(10L, elements = listOf(el("a"), el("b"), el("c"))),
        )
        // Same structural screen: b vanished, d appeared, a moved.
        val result = engine.observe(
            observed(
                10L,
                elements = listOf(el("a", left = 40), el("c"), el("d")),
                now = 2_000L,
            ),
        )
        assertFalse(result.isNewScreen)
        assertEquals(1, result.added)
        assertEquals(1, result.removed)
        assertEquals(1, result.updated)
        assertEquals(1, store.screens.size)
        val learned = ElementCodec.decode(
            store.screens.getValue(10L).elementDigest,
        )
        assertEquals(setOf("a", "c", "d"), learned.map { it.key }.toSet())
        assertEquals(40, learned.first { it.key == "a" }.left)
        assertEquals(2, store.screens.getValue(10L).visitCount)
        assertEquals(1, store.screens.getValue(10L).changeCount)
    }

    @Test
    fun hashMoveKeepsHistoryAndEdgeWeights() = runBlocking {
        val store = FakeStore()
        val engine = ScreenLearningEngine(store)
        val elements = listOf(el("a"), el("b"))
        engine.observe(observed(10L, elements = elements))
        engine.observe(observed(11L, elements = listOf(el("c"))))
        store.insertEdge(
            EdgeEntity(
                fromHash = 10L, toHash = 11L, action = "tap:a",
                packageName = "com.app", versionCode = 1L,
                successCount = 0, failureCount = 3,
                weight = BLOCKED_WEIGHT, lastUsedMs = 1_000L,
            ),
        )
        // Content wobble: same signature, new canonical hash.
        engine.observe(
            observed(99L, elements = listOf(el("a", left = 5), el("b")), now = 2_000L),
        )
        assertFalse(store.screens.containsKey(10L))
        assertTrue(store.screens.containsKey(99L))
        assertEquals(2, store.screens.getValue(99L).visitCount)
        val edge = store.edges.single()
        assertEquals(99L, edge.fromHash)
        assertEquals(BLOCKED_WEIGHT, edge.weight, 0.0)
        assertEquals(3, edge.failureCount)
    }

    @Test
    fun trustGatingRequiresVersionAndStability() = runBlocking {
        val store = FakeStore()
        val engine = ScreenLearningEngine(store)
        val elements = listOf(el("a"), el("b"))
        // Fresh screen: not yet trusted for Tier 0.
        engine.observe(observed(10L, elements = elements))
        assertFalse(engine.isTrustedKnownScreen("com.app", 1L, 10L))
        // Stable revisits earn trust.
        repeat(4) { i ->
            engine.observe(observed(10L, elements = elements, now = 2_000L + i))
        }
        assertTrue(engine.isTrustedKnownScreen("com.app", 1L, 10L))
        // Wrong version never trusted, even before purge runs.
        assertFalse(engine.isTrustedKnownScreen("com.app", 2L, 10L))

        // A screen that changes every visit decays below threshold.
        val store2 = FakeStore()
        val engine2 = ScreenLearningEngine(store2)
        repeat(6) { i ->
            engine2.observe(
                observed(
                    20L,
                    elements = listOf(el("a", left = i * 10), el("b")),
                    now = 1_000L + i,
                ),
            )
        }
        assertFalse(engine2.isTrustedKnownScreen("com.app", 1L, 20L))
    }

    @Test
    fun staleEdgesToRemovedScreensAreSwept() = runBlocking {
        val store = FakeStore()
        val engine = ScreenLearningEngine(store)
        engine.observe(observed(10L, elements = listOf(el("a"))))
        store.insertEdge(
            EdgeEntity(
                fromHash = 10L, toHash = 777L, action = "tap:a",
                packageName = "com.app", versionCode = 1L,
                successCount = 1, failureCount = 0, weight = 0.9,
                lastUsedMs = 1_000L,
            ),
        )
        assertEquals(1, engine.sweepStaleEdges("com.app"))
        assertTrue(store.edges.isEmpty())
    }

    @Test
    fun codecAndSignatureAreStable() {
        val elements = listOf(el("b"), el("a", text = "Hello"))
        val decoded = ElementCodec.decode(ElementCodec.encode(elements))
        assertEquals(elements.sortedBy { it.key }, decoded)
        assertEquals(
            ScreenIdentity.signature(elements),
            ScreenIdentity.signature(elements.reversed()),
        )
        assertEquals(
            Triple(1, 1, 1),
            reconcileCounts(
                listOf(el("a"), el("b")),
                listOf(el("a", left = 9), el("c")),
            ),
        )
    }
}
