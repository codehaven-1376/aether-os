package com.aetheros.jnillm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelPoolManagerTest {

    private fun heavy(name: String, mb: Long = 1_500L) = ModelSlot(
        name = name,
        filePath = "/models/$name.gguf",
        sizeBytes = mb * 1024 * 1024,
        kind = ModelKind.HEAVY_MULTIMODAL,
    )

    private fun small(name: String, bytes: Long) = ModelSlot(
        name = name,
        filePath = "/models/$name.onnx",
        sizeBytes = bytes,
        kind = ModelKind.SMALL_ONNX,
    )

    @Test
    fun `only one heavy model is hot at a time`() {
        val pool = ModelPoolManager()
        assertTrue(pool.register(heavy("llm")))
        assertTrue(pool.register(heavy("vlm")))

        assertTrue(pool.activate("llm"))
        assertEquals("llm", pool.hotHeavyModel()?.name)

        assertTrue(pool.activate("vlm"))
        assertEquals("vlm", pool.hotHeavyModel()?.name)
        val llm = pool.slots().first { it.name == "llm" }
        assertEquals(ModelState.WARM, llm.state)
    }

    @Test
    fun `registering a hot heavy model demotes the previous hot heavy model`() {
        val pool = ModelPoolManager()
        assertTrue(pool.register(heavy("llm")))
        assertTrue(pool.activate("llm"))

        val vlm = heavy("vlm").apply { state = ModelState.HOT }
        assertTrue(pool.register(vlm))

        assertEquals("vlm", pool.hotHeavyModel()?.name)
        assertEquals(ModelState.WARM, pool.slots().first { it.name == "llm" }.state)
    }

    @Test
    fun `small models are rejected once the combined 600 MB budget would break`() {
        val pool = ModelPoolManager()
        val budget = ModelPoolManager.SMALL_MODEL_BUDGET_BYTES

        assertTrue(pool.register(small("ecapa", budget - 1_000L)))
        assertTrue(pool.register(small("minilm", 1_000L)))
        assertEquals(budget, pool.totalSmallBytes())

        // One byte over the combined budget: rejected, nothing registered.
        assertFalse(pool.register(small("yolo", 1L)))
        assertEquals(budget, pool.totalSmallBytes())
        assertEquals(2, pool.slots().size)
    }

    @Test
    fun `a single small model larger than the whole budget is rejected`() {
        val pool = ModelPoolManager()
        assertFalse(
            pool.register(small("huge", ModelPoolManager.SMALL_MODEL_BUDGET_BYTES + 1L))
        )
        assertTrue(pool.slots().isEmpty())
    }

    @Test
    fun `heavy model larger than the RAM ceiling is rejected`() {
        val pool = ModelPoolManager()
        val tooBig = ModelSlot(
            name = "monster",
            filePath = "/models/monster.gguf",
            sizeBytes = ModelPoolManager.TOTAL_RAM_CEILING_BYTES + 1L,
            kind = ModelKind.HEAVY_MULTIMODAL,
        )
        assertFalse(pool.register(tooBig))
        assertNull(pool.hotHeavyModel())
    }

    @Test
    fun `duplicate names and unknown activations are refused`() {
        val pool = ModelPoolManager()
        assertTrue(pool.register(heavy("llm")))
        assertFalse(pool.register(heavy("llm")))
        assertFalse(pool.activate("nope"))
        pool.deactivate("nope") // must not throw
    }

    @Test
    fun `deactivate drops the hot model to warm`() {
        val pool = ModelPoolManager()
        assertTrue(pool.register(heavy("llm")))
        assertTrue(pool.activate("llm"))
        pool.deactivate("llm")
        assertNull(pool.hotHeavyModel())
        assertEquals(ModelState.WARM, pool.slots().first().state)
    }

    @Test
    fun `budget report names the hot model and both budgets`() {
        val pool = ModelPoolManager()
        assertTrue(pool.register(heavy("llm")))
        assertTrue(pool.register(small("ecapa", 50L * 1024 * 1024)))
        assertTrue(pool.activate("llm"))

        val report = pool.budgetReport()
        assertTrue(report.contains("llm"))
        assertTrue(report.contains("600"))
        assertTrue(report.contains("50"))
    }

    @Test
    fun `mapModelFile maps a real file and returns null for a missing one`() {
        val pool = ModelPoolManager()
        assertNull(pool.mapModelFile("/definitely/not/a/model.onnx"))

        val tmp = File.createTempFile("aether-model", ".onnx")
        try {
            tmp.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
            val buffer = pool.mapModelFile(tmp.absolutePath)
            assertTrue(buffer != null)
            assertEquals(8, buffer!!.capacity())
            assertEquals(1.toByte(), buffer.get(0))
            assertEquals(8.toByte(), buffer.get(7))
        } finally {
            tmp.delete()
        }
    }
}
