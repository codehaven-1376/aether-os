package com.aetheros.reflex

import com.aetheros.common.ActionContract
import com.aetheros.common.Bounds
import com.aetheros.common.TargetIdentity
import com.aetheros.common.WorkerMesh
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentityRoutesTest {

    private val fullCaps = RouteCapabilities(
        selfSupportsAction = true,
        ancestorSupportsAction = true,
        focusable = true,
        editable = true,
        intentAvailable = true,
        globalAvailable = true,
    )

    @Test
    fun `route selection order is fastest verified first`() {
        val routes = IdentityRoutePlanner.plan(
            IdentityActionKind.CLICK, fullCaps, identityScore = 0.95f,
        )
        assertEquals(
            listOf(
                ActRoute.NODE_ACTION,
                ActRoute.ANCESTOR_ACTION,
                ActRoute.FOCUS_CLICK,
                ActRoute.FOCUS_NAV,
                ActRoute.INTENT,
            ),
            routes,
        )
    }

    @Test
    fun `ancestor fallback when self cannot act`() {
        val routes = IdentityRoutePlanner.plan(
            IdentityActionKind.CLICK,
            fullCaps.copy(selfSupportsAction = false),
            identityScore = 0.9f,
        )
        assertEquals(ActRoute.ANCESTOR_ACTION, routes.first())
    }

    @Test
    fun `identity mismatch rejects every route`() {
        val routes = IdentityRoutePlanner.plan(
            IdentityActionKind.CLICK, fullCaps, identityScore = 0.2f,
        )
        assertTrue("wrong identity runs no route", routes.isEmpty())
    }

    @Test
    fun `cached winning route is tried first when still capable`() {
        val routes = IdentityRoutePlanner.plan(
            IdentityActionKind.CLICK, fullCaps, identityScore = 0.95f,
            cachedRoute = ActRoute.FOCUS_CLICK,
        )
        assertEquals(ActRoute.FOCUS_CLICK, routes.first())
        assertEquals(5, routes.size)
    }

    @Test
    fun `set text and global routes`() {
        assertEquals(
            listOf(ActRoute.SET_TEXT, ActRoute.FOCUS_CLICK),
            IdentityRoutePlanner.plan(
                IdentityActionKind.SET_TEXT, fullCaps, 0.9f,
            ),
        )
        assertEquals(
            listOf(ActRoute.GLOBAL),
            IdentityRoutePlanner.plan(
                IdentityActionKind.GLOBAL, fullCaps, 0f,
            ),
        )
    }

    @Test
    fun `no route offers nearest identity route never coordinate`() {
        assertEquals(
            ActRoute.FOCUS_NAV,
            IdentityRoutePlanner.nearestOffer(
                RouteCapabilities(focusable = true),
            ),
        )
        assertEquals(
            ActRoute.INTENT,
            IdentityRoutePlanner.nearestOffer(
                RouteCapabilities(intentAvailable = true),
            ),
        )
        assertNull(
            IdentityRoutePlanner.nearestOffer(RouteCapabilities()),
        )
    }

    @Test
    fun `plan carries identity and no coordinates`() {
        val plan = TestFixtures.plan()
        val json = ActionContract.toJson(plan)
        assertFalse(json.contains("target_bounds"))
        assertFalse(json.contains("\"left\""))
        assertTrue(json.contains("target_identity"))
        assertEquals(plan, ActionContract.fromJson(json))
    }

    @Test
    fun `coordinate plan JSON is refused outright`() {
        val coordinateJson = """
            {
              "schema_version": 1,
              "request_id": "req-x",
              "ts_ms": 1767000000000,
              "expiry_ms": 1767000060000,
              "package_name": "com.example.app",
              "screen_hash_before": 42,
              "expected_postcondition": "hash_changed",
              "gesture": "tap",
              "target_bounds": {"left": 10, "top": 20, "right": 110, "bottom": 120},
              "source": "local_llm",
              "confidence": 0.9,
              "verified_identity": true
            }
        """.trimIndent()
        assertNull(ActionContract.fromJson(coordinateJson))
        val swipeJson = coordinateJson
            .replace("\"tap\"", "\"swipe_up\"")
            .replace(
                "\"target_bounds\": {\"left\": 10, \"top\": 20, " +
                    "\"right\": 110, \"bottom\": 120},",
                "\"target_identity\": {\"text\": \"Play\"},",
            )
        assertNull(
            "swipe is not an action anymore",
            ActionContract.fromJson(swipeJson),
        )
    }

    @Test
    fun `route cache is version and trust gated`() {
        val cache = IdentityRouteCache()
        val identity = TargetIdentity(text = "Play")
        cache.record(
            "com.example.app", 7L, identity, ActRoute.FOCUS_CLICK, 12L,
        )
        assertEquals(
            ActRoute.FOCUS_CLICK,
            cache.lookup("com.example.app", 7L, identity, true),
        )
        assertNull(
            "version mismatch: stale route never trusted",
            cache.lookup("com.example.app", 8L, identity, true),
        )
        assertNull(
            "untrusted screen: no cached route",
            cache.lookup("com.example.app", 7L, identity, false),
        )
        cache.invalidatePackage("com.example.app")
        assertNull(cache.lookup("com.example.app", 7L, identity, true))
    }

    @Test
    fun `parallel verification matches sequential best match`() =
        runBlocking {
            val identity = NodeIdentity.fromTargetIdentity(
                TargetIdentity(text = "Play"),
            )
            val candidates = listOf(
                TestFixtures.node(
                    text = "Settings", bounds = Bounds(0, 0, 200, 80),
                ),
                TestFixtures.node(
                    text = "Play", bounds = Bounds(0, 100, 200, 180),
                    clickable = true,
                ),
                TestFixtures.node(
                    text = "Pause", bounds = Bounds(0, 200, 200, 280),
                ),
            )
            val mesh = WorkerMesh(parallelism = 2)
            try {
                val parallel = IdentityVerifier.bestMatchParallel(
                    identity, candidates, mesh,
                )
                val sequential = NodeIdentityMatcher.bestMatch(
                    identity, candidates,
                )
                assertEquals(sequential?.first?.text, parallel?.first?.text)
                assertEquals(
                    sequential!!.second, parallel!!.second, 0.0001f,
                )
            } finally {
                mesh.close()
            }
        }
}
