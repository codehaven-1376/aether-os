package com.aetheros.jnillm

import java.io.File
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/** What a model costs to keep resident. */
enum class ModelKind {
    /** Unified multimodal / LLM / VLM class. At most one may be HOT at a time. */
    HEAVY_MULTIMODAL,

    /** Small ONNX models (speaker embedding, MiniLM, YOLO-nano, ...). Shared 600 MB budget. */
    SMALL_ONNX,
}

/** Residency state of a registered model. */
enum class ModelState {
    /** On disk only; loading it will pay full cold-start cost. */
    COLD,

    /** Mapped / page-cache resident but not the active heavy model; cheap to promote. */
    WARM,

    /** Fully resident and serving inference right now. */
    HOT,
}

/**
 * One model known to the pool.
 *
 * [sizeBytes] is the on-disk (and therefore mmap / page-cache) footprint; it is
 * what the budgets below are charged against, whether or not every page is
 * currently faulted in.
 */
data class ModelSlot(
    val name: String,
    val filePath: String,
    val sizeBytes: Long,
    val kind: ModelKind,
    var state: ModelState = ModelState.COLD,
)

/**
 * Enforces the AETHER-OS memory rules:
 *
 *  - **One heavy model resident.** Activating a [ModelKind.HEAVY_MULTIMODAL]
 *    model demotes any other HOT heavy model to [ModelState.WARM]. The local
 *    LLM, the VLM and the grounding model can never all be hot together.
 *  - **Small models share a hard 600 MB budget.** Registering a
 *    [ModelKind.SMALL_ONNX] model that would push the combined small-model
 *    footprint over [SMALL_MODEL_BUDGET_BYTES] is rejected outright.
 *  - Everything lives under a 4.2 GB total RAM ceiling
 *    ([TOTAL_RAM_CEILING_BYTES]) shared with the target app; a single heavy
 *    model larger than the ceiling can never be registered.
 *
 * mmap is not free RAM: pages faulted in from a memory-mapped model file sit
 * in the page cache and count toward memory pressure exactly like heap does
 * under Android's low-memory killer. Budgets here are therefore charged on
 * full file size, not on pages touched so far.
 *
 * All operations are synchronized; the pool is safe to touch from the reflex
 * thread and from model-loading coroutines concurrently.
 */
class ModelPoolManager {

    private val slotsByName = LinkedHashMap<String, ModelSlot>()

    /**
     * Register [slot]. Returns false (registering nothing) when the name is
     * already taken, the size is not positive, a small model would break the
     * 600 MB combined budget, or a heavy model alone exceeds the RAM ceiling.
     *
     * If [slot] arrives already [ModelState.HOT] and is heavy, any other HOT
     * heavy model is demoted to [ModelState.WARM] so the one-resident rule
     * holds from the moment of registration.
     */
    @Synchronized
    fun register(slot: ModelSlot): Boolean {
        if (slot.name.isBlank() || slot.sizeBytes <= 0L) return false
        if (slotsByName.containsKey(slot.name)) return false
        when (slot.kind) {
            ModelKind.SMALL_ONNX ->
                if (totalSmallBytes() + slot.sizeBytes > SMALL_MODEL_BUDGET_BYTES) return false
            ModelKind.HEAVY_MULTIMODAL ->
                if (slot.sizeBytes > TOTAL_RAM_CEILING_BYTES) return false
        }
        if (slot.kind == ModelKind.HEAVY_MULTIMODAL && slot.state == ModelState.HOT) {
            demoteOtherHotHeavyModels(exceptName = slot.name)
        }
        slotsByName[slot.name] = slot
        return true
    }

    /**
     * Promote the named model to [ModelState.HOT]. For a heavy model this
     * demotes every other HOT heavy model to [ModelState.WARM] (still mapped,
     * cheap to bring back, but no longer resident). Returns false if no model
     * with that name is registered.
     */
    @Synchronized
    fun activate(name: String): Boolean {
        val slot = slotsByName[name] ?: return false
        if (slot.kind == ModelKind.HEAVY_MULTIMODAL) {
            demoteOtherHotHeavyModels(exceptName = name)
        }
        slot.state = ModelState.HOT
        return true
    }

    /**
     * Take the named model out of the hot seat. It drops to [ModelState.WARM]:
     * still mapped / page-cache resident, but no longer the resident model.
     * Unknown names are ignored.
     */
    @Synchronized
    fun deactivate(name: String) {
        val slot = slotsByName[name] ?: return
        if (slot.state == ModelState.HOT) {
            slot.state = ModelState.WARM
        }
    }

    /** The currently HOT heavy model, or null if none is resident. */
    @Synchronized
    fun hotHeavyModel(): ModelSlot? =
        slotsByName.values.firstOrNull {
            it.kind == ModelKind.HEAVY_MULTIMODAL && it.state == ModelState.HOT
        }

    /** Combined footprint of all registered small models, in bytes. */
    @Synchronized
    fun totalSmallBytes(): Long =
        slotsByName.values
            .filter { it.kind == ModelKind.SMALL_ONNX }
            .sumOf { it.sizeBytes }

    /** Snapshot of all registered slots, in registration order. */
    @Synchronized
    fun slots(): List<ModelSlot> = slotsByName.values.toList()

    /** Human-readable budget summary for logs and the HUD. */
    @Synchronized
    fun budgetReport(): String {
        val small = slotsByName.values.filter { it.kind == ModelKind.SMALL_ONNX }
        val heavy = slotsByName.values.filter { it.kind == ModelKind.HEAVY_MULTIMODAL }
        val hot = hotHeavyModel()
        return buildString {
            append("ModelPool: ")
            append("small ${small.size} model(s) ${mb(totalSmallBytes())} MB / ")
            append("${mb(SMALL_MODEL_BUDGET_BYTES)} MB budget; ")
            append("heavy ${heavy.size} model(s), hot=${hot?.name ?: "none"}")
            if (hot != null) append(" (${mb(hot.sizeBytes)} MB)")
            append("; RAM ceiling ${mb(TOTAL_RAM_CEILING_BYTES)} MB")
        }
    }

    /**
     * Memory-map a model file read-only, or return null if it cannot be mapped
     * (missing, empty, unreadable, ...).
     *
     * The returned buffer is backed by the page cache: pages faulted in count
     * toward memory pressure even though they never touch the Java heap, which
     * is why [ModelPoolManager] charges full file size against its budgets.
     * There is no explicit unmap on Android; the mapping is released when the
     * buffer is garbage collected, so drop the reference to evict.
     */
    fun mapModelFile(path: String): MappedByteBuffer? {
        return try {
            val file = File(path)
            if (!file.isFile || file.length() <= 0L) return null
            RandomAccessFile(file, "r").use { raf ->
                raf.channel.map(FileChannel.MapMode.READ_ONLY, 0L, raf.length())
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Demote every HOT heavy model except [exceptName] to WARM. Caller holds the lock. */
    private fun demoteOtherHotHeavyModels(exceptName: String) {
        for (other in slotsByName.values) {
            if (other.name != exceptName &&
                other.kind == ModelKind.HEAVY_MULTIMODAL &&
                other.state == ModelState.HOT
            ) {
                other.state = ModelState.WARM
            }
        }
    }

    private fun mb(bytes: Long): Long = bytes / (1024L * 1024L)

    companion object {
        /** Hard combined ceiling for all small ONNX models: 600 MB. */
        const val SMALL_MODEL_BUDGET_BYTES: Long = 600L * 1024 * 1024

        /** Total RAM ceiling (app + models + target app): 4.2 GB. */
        val TOTAL_RAM_CEILING_BYTES: Long = (4.2 * 1024 * 1024 * 1024).toLong()
    }
}
