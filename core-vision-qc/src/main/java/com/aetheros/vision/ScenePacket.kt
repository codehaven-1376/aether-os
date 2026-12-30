package com.aetheros.vision

import com.aetheros.common.AetherWorkers
import com.aetheros.common.Bounds
import com.aetheros.common.ByteGovernor
import com.aetheros.common.Lane
import com.aetheros.common.WorkerMesh
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Machine-format visuals: the full screen as data, not pixels.
 *
 * A screenshot judge pays for vision encoding on every action (768px
 * image in, seconds of CPU). The eye already perceives the screen as
 * elements, so the judge should read elements: this packet encodes an
 * [EyeFrame] as dictionary-encoded strings, per-mille quantized bounds,
 * flag bytes and confidence bytes — typically a few hundred bytes for a
 * full screen, versus ~1.7 MB of raw RGB for a 768x768 screenshot
 * (768*768*3) and hundreds of image tokens in the model. The terse
 * text rendering ([renderText]) is what the local model reads in
 * text-only mode: a 40-element screen renders to roughly 1-2 KB of
 * text, a few hundred tokens, no vision tower at all.
 *
 * Delta encoding against the previous frame carries only removed ids
 * and upserted (appeared / moved / changed-text) elements, so a mostly
 * unchanged screen costs tens of bytes. Deterministic: elements are
 * sorted reading-order before encoding, so the same frame always
 * produces the same bytes. Lossless for text and flags; bounds are
 * lossless within per-mille quantization (<=0.1% of screen size, far
 * below tap precision). Pure Kotlin, unit-tested.
 */
object ScenePacket {

    private const val MAGIC_A = 0x41 // 'A'
    private const val MAGIC_B = 0x53 // 'S'
    private const val VERSION = 1
    private const val FLAG_DELTA = 1
    private const val FLAG_STREAM = 2

    /** Elements per streamed block (own dictionary per block). */
    const val STREAM_BLOCK_ELEMENTS = 256

    private const val ELEM_CLICKABLE = 1
    private const val ELEM_OCR = 2
    private const val ELEM_VISIBLE = 4
    private const val ELEM_CANVAS = 8

    /** Elements sorted reading-order: the canonical packet order. */
    fun sorted(elements: List<EyeElement>): List<EyeElement> =
        elements.sortedWith(
            compareBy<EyeElement> { it.bounds.top }
                .thenBy { it.bounds.left }
                .thenBy { it.text }
                .thenBy { it.source.ordinal },
        )

    /**
     * Encode [frame]. When [previous] is given (same package), emits a
     * delta packet; [decode] then requires that same previous frame.
     * Screen size is derived from element extents when not supplied.
     */
    fun encode(
        frame: EyeFrame,
        previous: EyeFrame? = null,
        screenWidth: Int = 0,
        screenHeight: Int = 0,
    ): ByteArray {
        val width = if (screenWidth > 0) screenWidth else deriveWidth(frame, previous)
        val height = if (screenHeight > 0) screenHeight else deriveHeight(frame, previous)
        val current = sorted(frame.elements)
        val prev = if (previous != null &&
            previous.packageName == frame.packageName
        ) {
            sorted(previous.elements)
        } else {
            emptyList()
        }
        return encodeWithKeys(
            frame, previous, width, height, current, prev,
            currentKeys = current.map { key(it, width, height) },
            prevKeys = prev.map { key(it, width, height) },
        )
    }

    /**
     * Same bytes as [encode], element-key computation fanned out over
     * the worker mesh. On crore-byte streams (thousands of elements
     * across many frames) keying parallelises; the merge is
     * index-ordered so output is byte-identical — asserted in tests.
     */
    suspend fun encodeParallel(
        frame: EyeFrame,
        previous: EyeFrame? = null,
        screenWidth: Int = 0,
        screenHeight: Int = 0,
        mesh: WorkerMesh = AetherWorkers.mesh,
        lane: Lane = Lane.HIGH,
    ): ByteArray {
        val width = if (screenWidth > 0) screenWidth else deriveWidth(frame, previous)
        val height = if (screenHeight > 0) screenHeight else deriveHeight(frame, previous)
        val current = sorted(frame.elements)
        val prev = if (previous != null &&
            previous.packageName == frame.packageName
        ) {
            sorted(previous.elements)
        } else {
            emptyList()
        }
        return encodeWithKeys(
            frame, previous, width, height, current, prev,
            currentKeys = mesh.mapParallel(current, lane) {
                key(it, width, height)
            },
            prevKeys = mesh.mapParallel(prev, lane) {
                key(it, width, height)
            },
        )
    }

    private fun encodeWithKeys(
        frame: EyeFrame,
        previous: EyeFrame?,
        width: Int,
        height: Int,
        current: List<EyeElement>,
        prev: List<EyeElement>,
        currentKeys: List<String>,
        prevKeys: List<String>,
    ): ByteArray {
        val delta = previous != null && previous.packageName == frame.packageName
        val out = ByteArrayOutputStream()
        out.write(MAGIC_A); out.write(MAGIC_B); out.write(VERSION)
        out.write(if (delta) FLAG_DELTA else 0)
        writeVarInt(out, width); writeVarInt(out, height)
        writeVarLong(out, frame.timestampMs)
        writeLongBE(out, frame.screenHash)
        writeString(out, frame.packageName)

        if (!delta) {
            val dict = dictionary(current)
            writeDictionary(out, dict)
            writeVarInt(out, current.size)
            current.forEach { writeElement(out, it, dict, width, height) }
            return out.toByteArray()
        }

        val prevIndexByKey = HashMap<String, ArrayDeque<Int>>()
        prevKeys.forEachIndexed { index, k ->
            prevIndexByKey.getOrPut(k) { ArrayDeque() }.addLast(index)
        }
        // Exact matches are unchanged and cost nothing. Remaining current
        // elements that overlap a remaining previous element are upserts
        // against that id (moved / changed text); the rest are new.
        val matchedPrev = BooleanArray(prev.size)
        val upserts = ArrayList<Pair<Int, EyeElement>>() // id+1, 0 = new
        val unmatchedCurrent = ArrayList<EyeElement>()
        current.forEachIndexed { index, element ->
            val queue = prevIndexByKey[currentKeys[index]]
            val prevIndex = queue?.removeFirstOrNull()
            if (prevIndex != null) matchedPrev[prevIndex] = true
            else unmatchedCurrent.add(element)
        }
        // Overlap candidates from the spatial grid, not an O(n^2)
        // scan: at lacs of positions only grid neighbours are checked,
        // exact IoU still decides, smallest id wins ties as before.
        val prevIndex = if (unmatchedCurrent.isEmpty()) {
            null
        } else {
            SpatialIndex.fromElements(prev, width, height)
        }
        for (element in unmatchedCurrent) {
            var bestId = -1
            var bestIou = 0.5f
            val query = SpatialIndex.toPerMille(element.bounds, width, height)
            val expanded = Bounds(
                (query.left - 2).coerceAtLeast(0),
                (query.top - 2).coerceAtLeast(0),
                (query.right + 2).coerceAtMost(1000),
                (query.bottom + 2).coerceAtMost(1000),
            )
            val candidateIds = prevIndex?.inRect(expanded)
                ?.map { it.id.toInt() }
                .orEmpty()
            for (i in candidateIds) {
                if (matchedPrev[i]) continue
                val overlap = iou(prev[i].bounds, element.bounds)
                if (overlap > bestIou) { bestIou = overlap; bestId = i }
            }
            if (bestId >= 0) {
                matchedPrev[bestId] = true
                upserts.add(bestId + 1 to element)
            } else {
                upserts.add(0 to element)
            }
        }
        val removed = prev.indices.filter { !matchedPrev[it] }
        val dict = dictionary(upserts.map { it.second })
        writeDictionary(out, dict)
        writeVarInt(out, removed.size)
        removed.forEach { writeVarInt(out, it) }
        writeVarInt(out, upserts.size)
        upserts.forEach { (idPlusOne, element) ->
            writeVarInt(out, idPlusOne)
            writeElement(out, element, dict, width, height)
        }
        return out.toByteArray()
    }

    /**
     * Streaming encode for crore-byte position flows: elements are
     * consumed from a [Sequence] in blocks and emitted to [sink] in
     * chunks of at most [maxChunkBytes], each chunk spending
     * [ByteGovernor] budget under the in-flight cap. The full packet
     * — and the full element list — never exist as one allocation,
     * so 10,000,000+ bytes stream through bounded memory instead of
     * crashing the app. Elements are taken in caller order (reading
     * order expected); bounds are pixel coordinates against
     * [screenWidth]/[screenHeight] (1000x1000 = already per-mille).
     * Returns total bytes emitted. Wire format: header, then blocks
     * of (count, dictionary, elements), terminated by a zero count;
     * [decodeStream] reads it back.
     */
    suspend fun encodeStream(
        elements: Sequence<EyeElement>,
        packageName: String,
        timestampMs: Long,
        screenHash: Long,
        screenWidth: Int = 1000,
        screenHeight: Int = 1000,
        governor: ByteGovernor = AetherWorkers.bytes,
        lane: Lane = Lane.HIGH,
        maxChunkBytes: Int = ByteGovernor.MAX_CHUNK_BYTES,
        blockElements: Int = STREAM_BLOCK_ELEMENTS,
        sink: suspend (ByteArray) -> Unit,
    ): Long {
        require(maxChunkBytes in 1..ByteGovernor.MAX_CHUNK_BYTES) {
            "chunk must be 1..${ByteGovernor.MAX_CHUNK_BYTES}"
        }
        require(blockElements >= 1) { "block must hold >= 1 element" }
        val width = screenWidth.coerceAtLeast(1)
        val height = screenHeight.coerceAtLeast(1)
        val writer = ChunkWriter(maxChunkBytes) { chunk ->
            governor.acquire(lane, chunk.size.toLong())
            governor.withInFlight(lane, chunk.size.toLong()) {
                sink(chunk)
            }
            governor.recordOut(lane, chunk.size.toLong())
        }
        writer.writeByte(MAGIC_A); writer.writeByte(MAGIC_B)
        writer.writeByte(VERSION); writer.writeByte(FLAG_STREAM)
        writer.writeVarInt(width); writer.writeVarInt(height)
        writer.writeVarLong(timestampMs)
        writer.writeLongBE(screenHash)
        writer.writeString(packageName)
        for (block in elements.chunked(blockElements)) {
            val dict = dictionary(block)
            writer.writeVarInt(block.size)
            writer.writeVarInt(dict.size)
            for (text in dict.keys) writer.writeString(text)
            for (element in block) {
                val segment = ByteArrayOutputStream()
                writeElement(segment, element, dict, width, height)
                writer.writeBytes(segment.toByteArray())
            }
        }
        writer.writeVarInt(0)
        writer.finish()
        return writer.totalBytes
    }

    /** Read back an [encodeStream] packet held in memory (tests/small). */
    fun decodeStream(bytes: ByteArray): EyeFrame {
        val reader = Reader(bytes)
        require(reader.readByte() == MAGIC_A && reader.readByte() == MAGIC_B) {
            "not a ScenePacket"
        }
        require(reader.readByte() == VERSION) { "unsupported ScenePacket version" }
        require(reader.readByte() and FLAG_STREAM != 0) { "not a stream packet" }
        val width = reader.readVarInt()
        val height = reader.readVarInt()
        val timestampMs = reader.readVarLong()
        val screenHash = reader.readLongBE()
        val packageName = reader.readString()
        val elements = ArrayList<EyeElement>()
        while (true) {
            val count = reader.readVarInt()
            if (count == 0) break
            val dict = reader.readDictionary()
            repeat(count) { elements.add(reader.readElement(dict, width, height)) }
        }
        return EyeFrame(packageName, timestampMs, elements, screenHash)
    }

    /**
     * Buffers writer output and emits bounded chunks. A single huge
     * string is split across chunks, never held whole downstream.
     */
    private class ChunkWriter(
        private val maxChunkBytes: Int,
        private val emit: suspend (ByteArray) -> Unit,
    ) {
        private val buffer = ByteArrayOutputStream()
        var totalBytes: Long = 0L
            private set

        suspend fun writeByte(value: Int) {
            buffer.write(value)
            flushFull()
        }

        suspend fun writeBytes(bytes: ByteArray) {
            var offset = 0
            while (offset < bytes.size) {
                val room = maxChunkBytes - buffer.size()
                val take = minOf(room, bytes.size - offset)
                buffer.write(bytes, offset, take)
                offset += take
                flushFull()
            }
        }

        suspend fun writeVarInt(value: Int) = writeVarLong(value.toLong())

        suspend fun writeVarLong(value: Long) {
            val segment = ByteArrayOutputStream()
            ScenePacket.writeVarLong(segment, value)
            writeBytes(segment.toByteArray())
        }

        suspend fun writeLongBE(value: Long) {
            val segment = ByteArrayOutputStream()
            ScenePacket.writeLongBE(segment, value)
            writeBytes(segment.toByteArray())
        }

        suspend fun writeString(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            writeVarInt(bytes.size)
            writeBytes(bytes)
        }

        private suspend fun flushFull() {
            while (buffer.size() >= maxChunkBytes) {
                val all = buffer.toByteArray()
                val chunk = all.copyOf(maxChunkBytes)
                buffer.reset()
                if (all.size > maxChunkBytes) {
                    buffer.write(all, maxChunkBytes, all.size - maxChunkBytes)
                }
                totalBytes += chunk.size
                emit(chunk)
            }
        }

        suspend fun finish() {
            if (buffer.size() > 0) {
                val chunk = buffer.toByteArray()
                buffer.reset()
                totalBytes += chunk.size
                emit(chunk)
            }
        }
    }

    /** Decode a packet. Delta packets require the [previous] frame. */
    fun decode(bytes: ByteArray, previous: EyeFrame? = null): EyeFrame {
        val reader = Reader(bytes)
        require(reader.readByte() == MAGIC_A && reader.readByte() == MAGIC_B) {
            "not a ScenePacket"
        }
        require(reader.readByte() == VERSION) { "unsupported ScenePacket version" }
        val flags = reader.readByte()
        val width = reader.readVarInt()
        val height = reader.readVarInt()
        val timestampMs = reader.readVarLong()
        val screenHash = reader.readLongBE()
        val packageName = reader.readString()
        val dict = reader.readDictionary()

        if (flags and FLAG_DELTA == 0) {
            val count = reader.readVarInt()
            val elements = List(count) { reader.readElement(dict, width, height) }
            return EyeFrame(packageName, timestampMs, elements, screenHash)
        }
        require(previous != null) { "delta ScenePacket needs previous frame" }
        val prev = sorted(previous.elements).toMutableList()
        val removedCount = reader.readVarInt()
        val removed = List(removedCount) { reader.readVarInt() }.toSet()
        val upsertCount = reader.readVarInt()
        val replacements = HashMap<Int, EyeElement>()
        val additions = ArrayList<EyeElement>()
        repeat(upsertCount) {
            val idPlusOne = reader.readVarInt()
            val element = reader.readElement(dict, width, height)
            if (idPlusOne == 0) additions.add(element)
            else replacements[idPlusOne - 1] = element
        }
        val elements = ArrayList<EyeElement>()
        prev.forEachIndexed { index, element ->
            when {
                index in removed -> Unit
                replacements.containsKey(index) -> elements.add(replacements.getValue(index))
                else -> elements.add(element)
            }
        }
        elements.addAll(additions)
        return EyeFrame(packageName, timestampMs, sorted(elements), screenHash)
    }

    /**
     * Terse model-input rendering: one element per line,
     * `id|text|x,y,w,h|flags` with per-mille coordinates and flag
     * letters c=clickable t=tree o=ocr. This is the Tier-1 judge input:
     * full visuals as machine format, no pixels, no vision tower.
     */
    fun renderText(frame: EyeFrame, maxElements: Int = 80): String {
        val elements = sorted(frame.elements).take(maxElements)
        val width = deriveWidth(frame, null).coerceAtLeast(1)
        val height = deriveHeight(frame, null).coerceAtLeast(1)
        val sb = StringBuilder()
        sb.append(frame.packageName).append('|').append(elements.size).append('\n')
        elements.forEachIndexed { id, element ->
            val b = element.bounds
            sb.append(id).append('|')
                .append(element.text.replace('|', ' ').replace('\n', ' ').take(60))
                .append('|')
                .append(perMille(b.left, width)).append(',')
                .append(perMille(b.top, height)).append(',')
                .append(perMille(b.width, width).coerceAtLeast(1)).append(',')
                .append(perMille(b.height, height).coerceAtLeast(1))
                .append('|')
            if (element.clickable) sb.append('c')
            sb.append(
                when (element.source) {
                    EyeSource.OCR -> 'o'
                    EyeSource.CANVAS -> 'v'
                    EyeSource.TREE -> 't'
                },
            )
            sb.append('\n')
        }
        return sb.toString()
    }

    /** Raw RGB byte size of a screenshot, for size comparisons. */
    fun screenshotRawBytes(width: Int, height: Int): Int = width * height * 3

    // -- internals --------------------------------------------------------

    private fun deriveWidth(frame: EyeFrame, previous: EyeFrame?): Int =
        maxOf(
            frame.elements.maxOfOrNull { it.bounds.right } ?: 0,
            previous?.elements?.maxOfOrNull { it.bounds.right } ?: 0,
            1,
        )

    private fun deriveHeight(frame: EyeFrame, previous: EyeFrame?): Int =
        maxOf(
            frame.elements.maxOfOrNull { it.bounds.bottom } ?: 0,
            previous?.elements?.maxOfOrNull { it.bounds.bottom } ?: 0,
            1,
        )

    private fun perMille(value: Int, total: Int): Int =
        (value.toFloat() * 1000f / total).roundToInt().coerceIn(0, 1000)

    private fun fromPerMille(value: Int, total: Int): Int =
        (value.toFloat() * total / 1000f).roundToInt()

    private fun key(element: EyeElement, width: Int, height: Int): String {
        val b = element.bounds
        return "${element.text}${element.source.ordinal}" +
            "${perMille(b.left, width)},${perMille(b.top, height)}," +
            "${perMille(b.width, width)},${perMille(b.height, height)}" +
            "${element.clickable}${confidenceByte(element.confidence)}"
    }

    private fun confidenceByte(confidence: Float): Int =
        (confidence.coerceIn(0f, 1f) * 255f).roundToInt()

    private fun dictionary(elements: List<EyeElement>): Map<String, Int> {
        val dict = LinkedHashMap<String, Int>()
        elements.forEach { if (it.text !in dict) dict[it.text] = dict.size }
        return dict
    }

    private fun writeDictionary(out: ByteArrayOutputStream, dict: Map<String, Int>) {
        writeVarInt(out, dict.size)
        dict.keys.forEach { writeString(out, it) }
    }

    private fun writeElement(
        out: ByteArrayOutputStream,
        element: EyeElement,
        dict: Map<String, Int>,
        width: Int,
        height: Int,
    ) {
        writeVarInt(out, dict.getValue(element.text))
        val b = element.bounds
        writeVarInt(out, perMille(b.left, width))
        writeVarInt(out, perMille(b.top, height))
        writeVarInt(out, perMille(b.width, width).coerceAtLeast(1))
        writeVarInt(out, perMille(b.height, height).coerceAtLeast(1))
        var flags = ELEM_VISIBLE
        if (element.clickable) flags = flags or ELEM_CLICKABLE
        if (element.source == EyeSource.OCR) flags = flags or ELEM_OCR
        if (element.source == EyeSource.CANVAS) flags = flags or ELEM_CANVAS
        out.write(flags)
        out.write(confidenceByte(element.confidence))
    }

    private fun writeString(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeVarInt(out, bytes.size)
        out.write(bytes)
    }

    private fun writeVarInt(out: ByteArrayOutputStream, value: Int) =
        writeVarLong(out, value.toLong())

    private fun writeVarLong(out: ByteArrayOutputStream, value: Long) {
        var v = (value shl 1) xor (value shr 63) // zigzag
        while (true) {
            val byte = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) { out.write(byte); return }
            out.write(byte or 0x80)
        }
    }

    private fun writeLongBE(out: ByteArrayOutputStream, value: Long) {
        for (shift in 56 downTo 0 step 8) {
            out.write(((value shr shift) and 0xFF).toInt())
        }
    }

    private class Reader(private val bytes: ByteArray) {
        private var pos = 0

        fun readByte(): Int {
            require(pos < bytes.size) { "truncated ScenePacket" }
            return bytes[pos++].toInt() and 0xFF
        }

        fun readVarLong(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val byte = readByte()
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) break
                shift += 7
                require(shift < 64) { "varint too long" }
            }
            return (result ushr 1) xor -(result and 1L) // zigzag decode
        }

        fun readVarInt(): Int = readVarLong().toInt()

        fun readLongBE(): Long {
            var result = 0L
            repeat(8) { result = (result shl 8) or readByte().toLong() }
            return result
        }

        fun readString(): String {
            val length = readVarInt()
            require(length >= 0 && pos + length <= bytes.size) {
                "truncated ScenePacket string"
            }
            val value = String(bytes, pos, length, Charsets.UTF_8)
            pos += length
            return value
        }

        fun readDictionary(): List<String> = List(readVarInt()) { readString() }

        fun readElement(dict: List<String>, width: Int, height: Int): EyeElement {
            val text = dict[readVarInt()]
            val left = fromPerMille(readVarInt(), width)
            val top = fromPerMille(readVarInt(), height)
            val w = fromPerMille(readVarInt(), width).coerceAtLeast(1)
            val h = fromPerMille(readVarInt(), height).coerceAtLeast(1)
            val flags = readByte()
            val confidence = readByte() / 255f
            return EyeElement(
                text = text,
                bounds = Bounds(left, top, left + w, top + h),
                source = when {
                    flags and ELEM_CANVAS != 0 -> EyeSource.CANVAS
                    flags and ELEM_OCR != 0 -> EyeSource.OCR
                    else -> EyeSource.TREE
                },
                confidence = confidence,
                clickable = flags and ELEM_CLICKABLE != 0,
            )
        }
    }
}
