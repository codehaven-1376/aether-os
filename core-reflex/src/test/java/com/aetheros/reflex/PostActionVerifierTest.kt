package com.aetheros.reflex

import com.aetheros.common.Postcondition
import com.aetheros.common.PostconditionType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostActionVerifierTest {

    private val verifier = PostActionVerifier()

    private fun planWith(postcondition: Postcondition) =
        TestFixtures.plan(postcondition = postcondition)

    @Test
    fun `text present succeeds when expected text appears`() {
        val before = TestFixtures.snapshot(root = TestFixtures.screenRoot(buttonText = "Play"))
        val after = TestFixtures.snapshot(root = TestFixtures.screenRoot(buttonText = "Now Playing"))
        val plan = planWith(
            Postcondition(PostconditionType.TEXT_PRESENT, "Now Playing", null, 3_000L),
        )
        assertTrue(verifier.verify(plan, before, after).success)
    }

    @Test
    fun `text present fails when expected text is missing`() {
        val before = TestFixtures.snapshot()
        val after = TestFixtures.snapshot()
        val plan = planWith(
            Postcondition(PostconditionType.TEXT_PRESENT, "Checkout complete", null, 3_000L),
        )
        assertFalse(verifier.verify(plan, before, after).success)
    }

    @Test
    fun `hash changed reflects canonical hash difference`() {
        val before = TestFixtures.snapshot(root = TestFixtures.screenRoot(clockText = "12:45 PM"))
        val clockOnly = TestFixtures.snapshot(root = TestFixtures.screenRoot(clockText = "12:46 PM"))
        val realChange = TestFixtures.snapshot(root = TestFixtures.screenRoot(buttonText = "Pause"))
        val plan = planWith(
            Postcondition(PostconditionType.HASH_CHANGED, null, null, 3_000L),
        )
        assertFalse(verifier.verify(plan, before, clockOnly).success)
        assertTrue(verifier.verify(plan, before, realChange).success)
    }

    @Test
    fun `node gone succeeds when text disappears`() {
        val before = TestFixtures.snapshot(root = TestFixtures.screenRoot(buttonText = "Loading"))
        val after = TestFixtures.snapshot(root = TestFixtures.screenRoot(buttonText = "Done"))
        val plan = planWith(
            Postcondition(PostconditionType.NODE_GONE, "Loading", null, 3_000L),
        )
        assertTrue(verifier.verify(plan, before, after).success)
    }

    @Test
    fun `package equals checks the after package`() {
        val before = TestFixtures.snapshot(packageName = "com.example.app")
        val after = TestFixtures.snapshot(packageName = "com.example.other")
        val plan = planWith(
            Postcondition(PostconditionType.PACKAGE_EQUALS, null, "com.example.other", 3_000L),
        )
        assertTrue(verifier.verify(plan, before, after).success)
    }
}
