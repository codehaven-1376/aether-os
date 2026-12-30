package com.aetheros.vision

import com.aetheros.common.Bounds
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Canvas/game perception: synthesize the node tree the app never gave.
 *
 * Owner order: "Canvas games nodes ni ha, is ka btana hal ni, find
 * solution build something new." Canvas screens expose no accessibility
 * nodes, and coordinates are never trusted. So the eye builds its own
 * objects from pixels and treats them exactly like nodes:
 *
 *  1. Segment: connected components over a colour/edge mask (background
 *     colour removed), merged with OCR text regions and fingerprinted
 *     like logos. Each object gets identity (fingerprint + label +
 *     role), never just a position.
 *  2. Track: objects are matched frame-to-frame by fingerprint and
 *     motion prediction, so identity survives movement/animation.
 *     Relations (above/below/inside/near) and delta events
 *     (appeared/vanished/moved/changed) come from the tracker.
 *  3. Virtual node tree: objects are exposed as [VirtualNode]s and as
 *     ordinary [EyeElement]s (source CANVAS), so grounding, ScenePacket
 *     and the tiered judge treat canvas exactly like a node screen.
 *  4. Act closed-loop: before acting, the object is re-located by
 *     fingerprint in a FRESH frame and identity + preview are verified;
 *     only then is input dispatched at the verified object's centre,
 *     and the expected delta is checked after. Honest note: OS input
 *     is positional at the lowest level, but trust here is identity —
 *     the position is a fresh, verified by-product of re-finding the
 *     object, never a stored guess from memory or a packet. A moved
 *     object is re-located, never tapped at its old place; a mismatch
 *     re-segments, never blind-repeats.
 *  5. Learn: virtual-node identity keys carry role + fingerprint into
 *     the graph learning layer under package+version, so the same
 *     version-mismatch purge and trust rules apply as node screens.
 *
 * Pure Kotlin over IntArray ARGB: unit-testable without Bitmap.
 * Screen analysis only: no face recognition or identification.
 */

enum class CanvasRole { BUTTON, TEXT, ICON, SPRITE, UNKNOWN }

/** One segmented canvas object with persistent identity. */
data class CanvasObject(
    /** Persistent tracker id; 0 before tracking assigns one. */
    val id: Long,
    val fingerprint: LogoFingerprint,
    /** OCR/learned label, null when the object carries no text. */
    val label: String?,
    val role: CanvasRole,
    val bounds: Bounds,
    val centroidX: Float,
    val centroidY: Float,
    /** Pixels per second, from tracking; 0 on first sight. */
    val velocityX: Float = 0f,
    val velocityY: Float = 0f,
    val meanColor: Int,
    val areaPx: Int,
    /** 0..1 segmentation confidence. */
    val confidence: Float,
    val clickableGuess: Boolean,
    val seenCount: Int = 1,
    val lastSeenMs: Long = 0L,
) {
    /** Display/grounding label: real label, else role word. */
    val displayLabel: String
        get() = label?.takeIf { it.isNotBlank() }
            ?: role.name.lowercase()

    /**
     * Learning identity: role + full fingerprint hex. Stored in graph
     * memory under package+version; purged on version mismatch like
     * every learned element.
     */
    val identityKey: String
        get() = "canvas:${role.name.lowercase()}:" +
            LogoFingerprints.encode(fingerprint)
                .joinToString("") { "%02x".format(it) }
}

enum class CanvasRelationKind { ABOVE, BELOW, INSIDE, NEAR }

data class CanvasRelation(
    val fromId: Long,
    val toId: Long,
    val kind: CanvasRelationKind,
)

enum class CanvasEventKind { APPEARED, VANISHED, MOVED, CHANGED }

data class CanvasEvent(
    val kind: CanvasEventKind,
    val objectId: Long,
    val dxPx: Float = 0f,
    val dyPx: Float = 0f,
)

/** One perceived canvas frame: objects + relations + delta events. */
data class CanvasFrame(
    val width: Int,
    val height: Int,
    val timestampMs: Long,
    val objects: List<CanvasObject>,
    val relations: List<CanvasRelation> = emptyList(),
    val events: List<CanvasEvent> = emptyList(),
) {
    fun virtualNodes(): List<VirtualNode> = objects.map { VirtualNode(it) }

    /** Canvas as an ordinary eye frame: same packet, same judge. */
    fun toEyeFrame(packageName: String, screenHash: Long): EyeFrame =
        EyeFrame(
            packageName = packageName,
            timestampMs = timestampMs,
            elements = virtualNodes().map { it.toEyeElement() },
            screenHash = screenHash,
        )
}

/**
 * A canvas object exposed like an accessibility node: stable id,
 * label, role, clickable guess, bounds, fingerprint identity.
 */
data class VirtualNode(val obj: CanvasObject) {
    val id: String get() = "canvas:${obj.id}"
    val label: String get() = obj.displayLabel
    val role: CanvasRole get() = obj.role
    val clickable: Boolean get() = obj.clickableGuess
    val bounds: Bounds get() = obj.bounds
    val confidence: Float get() = obj.confidence
    val fingerprint: LogoFingerprint get() = obj.fingerprint

    fun toEyeElement(): EyeElement = EyeElement(
        text = label,
        bounds = bounds,
        source = EyeSource.CANVAS,
        confidence = confidence,
        clickable = clickable,
        identityKey = obj.identityKey,
    )
}

object CanvasObjectEngine {

    const val MAX_OBJECTS = 64
    const val MAX_RELATIONS = 256

    /** Identity score at/above which a fresh object is the same one. */
    const val IDENTITY_THRESHOLD = 0.72f

    private const val BG_DISTANCE = 48f
    private const val EDGE_STEP = 64f
    private const val MAX_SAMPLED_PIXELS = 900_000

    /**
     * Segment one frame into objects. [ocrElements] merge by
     * containment (label inside/near an object); OCR text inside no
     * object becomes its own TEXT object. [learnedLabels] maps
     * identity-key prefixes to names learned earlier. [packet] is
     * accepted so callers can pass the Tier-2 machine format they
     * already built; segmentation itself reads pixels + OCR.
     */
    fun segment(
        width: Int,
        height: Int,
        pixels: IntArray,
        ocrElements: List<EyeElement> = emptyList(),
        packet: PixelFrame? = null,
        learnedLabels: Map<String, String> = emptyMap(),
        timestampMs: Long = 0L,
    ): CanvasFrame {
        require(width > 0 && height > 0) { "empty frame" }
        require(pixels.size >= width * height) { "pixel buffer too small" }
        // The packet is context for the caller (judge input); object
        // segmentation stays exact on pixels + OCR either way.
        val packetRegionCount = packet?.regions?.size ?: 0
        require(packetRegionCount >= 0) { "invalid packet" }

        var step = 1
        while ((width / step) * (height / step) > MAX_SAMPLED_PIXELS) step++
        val gw = max(1, width / step)
        val gh = max(1, height / step)

        fun sampled(gx: Int, gy: Int): Int {
            val x = min(width - 1, gx * step + step / 2)
            val y = min(height - 1, gy * step + step / 2)
            return pixels[y * width + x]
        }

        // Background = dominant quantised colour; canvas UI is drawn
        // ON something, and that something is not an object.
        val bgBins = HashMap<Int, Int>()
        val bgSums = HashMap<Int, LongArray>()
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val p = sampled(gx, gy)
                val key = ((red(p) shr 4) shl 8) or
                    ((green(p) shr 4) shl 4) or (blue(p) shr 4)
                bgBins[key] = (bgBins[key] ?: 0) + 1
                val sums = bgSums.getOrPut(key) { LongArray(3) }
                sums[0] += red(p); sums[1] += green(p); sums[2] += blue(p)
            }
        }
        val bgKey = bgBins.maxByOrNull { it.value }?.key ?: 0
        val bgCount = max(1, bgBins[bgKey] ?: 1)
        val bgSumsForKey = bgSums[bgKey] ?: LongArray(3)
        val bgR = (bgSumsForKey[0] / bgCount).toFloat()
        val bgG = (bgSumsForKey[1] / bgCount).toFloat()
        val bgB = (bgSumsForKey[2] / bgCount).toFloat()

        fun isObjectPixel(gx: Int, gy: Int): Boolean {
            val p = sampled(gx, gy)
            val dr = red(p) - bgR
            val dg = green(p) - bgG
            val db = blue(p) - bgB
            if (sqrt(dr * dr + dg * dg + db * db) > BG_DISTANCE) return true
            // Edge pixels belong to objects even when their fill is
            // close to the background (outlined buttons, glyphs).
            if (gx + 1 < gw &&
                colorStep(p, sampled(gx + 1, gy)) > EDGE_STEP
            ) return true
            if (gy + 1 < gh &&
                colorStep(p, sampled(gx, gy + 1)) > EDGE_STEP
            ) return true
            return false
        }

        val mask = BooleanArray(gw * gh)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                mask[gy * gw + gx] = isObjectPixel(gx, gy)
            }
        }

        // Connected components, 4-neighbour, iterative stack.
        val visited = BooleanArray(gw * gh)
        val minArea = max(12, gw * gh / 20_000)
        val maxArea = (gw * gh * 0.65f).toInt()
        data class Component(
            val bounds: Bounds,
            val area: Int,
            val centroidX: Float,
            val centroidY: Float,
            val meanColor: Int,
        )
        val components = ArrayList<Component>()
        val stack = IntArray(gw * gh)
        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            var area = 0
            var minX = gw; var minY = gh; var maxX = -1; var maxY = -1
            var sumX = 0L; var sumY = 0L
            var sumR = 0L; var sumG = 0L; var sumB = 0L
            while (sp > 0) {
                val cell = stack[--sp]
                val cx = cell % gw
                val cy = cell / gw
                area++
                if (cx < minX) minX = cx
                if (cy < minY) minY = cy
                if (cx > maxX) maxX = cx
                if (cy > maxY) maxY = cy
                sumX += cx; sumY += cy
                val p = sampled(cx, cy)
                sumR += red(p); sumG += green(p); sumB += blue(p)
                val neighbours = intArrayOf(
                    if (cx > 0) cell - 1 else -1,
                    if (cx + 1 < gw) cell + 1 else -1,
                    if (cy > 0) cell - gw else -1,
                    if (cy + 1 < gh) cell + gw else -1,
                )
                for (next in neighbours) {
                    if (next >= 0 && mask[next] && !visited[next]) {
                        visited[next] = true
                        stack[sp++] = next
                    }
                }
            }
            if (area < minArea || area > maxArea) continue
            val bounds = Bounds(
                left = minX * step,
                top = minY * step,
                right = min(width, (maxX + 1) * step),
                bottom = min(height, (maxY + 1) * step),
            )
            if (bounds.width < 6 || bounds.height < 6) continue
            components.add(
                Component(
                    bounds = bounds,
                    area = area * step * step,
                    centroidX = (sumX.toFloat() / area + 0.5f) * step,
                    centroidY = (sumY.toFloat() / area + 0.5f) * step,
                    meanColor = argb(
                        (sumR / area).toInt(),
                        (sumG / area).toInt(),
                        (sumB / area).toInt(),
                    ),
                ),
            )
        }

        // Drop components nested inside a much larger one: glyphs and
        // inner details are part of their parent object, not rivals.
        val kept = components.filter { candidate ->
            components.none { parent ->
                parent !== candidate &&
                    parent.area > candidate.area * 2 &&
                    contains(parent.bounds, candidate.bounds)
            }
        }.sortedWith(
            compareBy<Component> { it.bounds.top }
                .thenBy { it.bounds.left },
        ).take(MAX_OBJECTS)

        // OCR merge: text inside/near an object labels it.
        val usedOcr = BooleanArray(ocrElements.size)
        val objects = ArrayList<CanvasObject>()
        for (component in kept) {
            val labels = ArrayList<String>()
            var ocrConfidence = 0f
            ocrElements.forEachIndexed { index, element ->
                if (usedOcr[index] || element.text.isBlank()) return@forEachIndexed
                val cx = element.bounds.centerX
                val cy = element.bounds.centerY
                val near = cx in (component.bounds.left - 12)..(component.bounds.right + 12) &&
                    cy in (component.bounds.top - 12)..(component.bounds.bottom + 12)
                if (near) {
                    usedOcr[index] = true
                    labels.add(element.text.trim())
                    ocrConfidence = max(ocrConfidence, element.confidence)
                }
            }
            val label = labels.joinToString(" ").takeIf { it.isNotBlank() }
            objects.add(
                makeObject(
                    width, height, pixels, component.bounds,
                    component.centroidX, component.centroidY,
                    component.meanColor, component.area, label,
                    ocrConfidence, learnedLabels, timestampMs,
                ),
            )
        }
        // OCR text inside no segmented object is still a virtual node.
        ocrElements.forEachIndexed { index, element ->
            if (usedOcr[index] || element.text.isBlank() ||
                !element.bounds.isValid || objects.size >= MAX_OBJECTS
            ) return@forEachIndexed
            objects.add(
                makeObject(
                    width, height, pixels, element.bounds,
                    element.bounds.centerX.toFloat(),
                    element.bounds.centerY.toFloat(),
                    0, element.bounds.width * element.bounds.height,
                    element.text.trim(), element.confidence,
                    learnedLabels, timestampMs,
                ),
            )
        }

        // Temporary sequential ids so relations are meaningful even
        // before the tracker assigns persistent identity.
        val identified = objects.mapIndexed { index, obj ->
            obj.copy(id = (index + 1).toLong())
        }
        return CanvasFrame(
            width = width,
            height = height,
            timestampMs = timestampMs,
            objects = identified,
            relations = relations(identified, width, height),
        )
    }

    private fun makeObject(
        width: Int,
        height: Int,
        pixels: IntArray,
        bounds: Bounds,
        centroidX: Float,
        centroidY: Float,
        meanColor: Int,
        areaPx: Int,
        label: String?,
        ocrConfidence: Float,
        learnedLabels: Map<String, String>,
        timestampMs: Long,
    ): CanvasObject {
        val fingerprint =
            LogoFingerprints.fingerprint(pixels, width, height, bounds)
        val role = guessRole(bounds, label, width, height)
        val identity = "canvas:${role.name.lowercase()}:" +
            LogoFingerprints.encode(fingerprint)
                .joinToString("") { "%02x".format(it) }
        val learned = learnedLabels.entries
            .firstOrNull { (prefix, _) -> identity.startsWith(prefix) }
            ?.value
        val fill = areaPx.toFloat() /
            max(1, bounds.width * bounds.height).toFloat()
        val confidence = when {
            label != null -> max(0.75f, ocrConfidence)
            fill in 0.35f..1.0f -> 0.7f
            else -> 0.55f
        }
        return CanvasObject(
            id = 0L,
            fingerprint = fingerprint,
            label = label ?: learned,
            role = role,
            bounds = bounds,
            centroidX = centroidX,
            centroidY = centroidY,
            meanColor = meanColor,
            areaPx = areaPx,
            confidence = confidence,
            clickableGuess = role == CanvasRole.BUTTON ||
                role == CanvasRole.ICON,
            lastSeenMs = timestampMs,
        )
    }

    private fun guessRole(
        bounds: Bounds,
        label: String?,
        frameWidth: Int,
        frameHeight: Int,
    ): CanvasRole {
        val wFrac = bounds.width.toFloat() / max(1, frameWidth)
        val hFrac = bounds.height.toFloat() / max(1, frameHeight)
        val aspect = bounds.width.toFloat() / max(1, bounds.height)
        return when {
            label != null && wFrac >= 0.12f && hFrac in 0.02f..0.25f &&
                aspect >= 1.4f -> CanvasRole.BUTTON
            label != null && hFrac <= 0.08f -> CanvasRole.TEXT
            label != null -> CanvasRole.BUTTON
            wFrac <= 0.18f && hFrac <= 0.18f && aspect in 0.6f..1.7f ->
                CanvasRole.ICON
            wFrac >= 0.15f || hFrac >= 0.15f -> CanvasRole.SPRITE
            else -> CanvasRole.UNKNOWN
        }
    }

    /** Spatial relations between objects, capped and deterministic. */
    fun relations(
        objects: List<CanvasObject>,
        frameWidth: Int,
        frameHeight: Int,
    ): List<CanvasRelation> {
        val out = ArrayList<CanvasRelation>()
        val diag = sqrt(
            (frameWidth * frameWidth + frameHeight * frameHeight).toFloat(),
        )
        for (a in objects) {
            for (b in objects) {
                if (a === b || out.size >= MAX_RELATIONS) continue
                val kind = when {
                    contains(a.bounds, b.bounds) &&
                        a.bounds != b.bounds -> CanvasRelationKind.INSIDE
                    xOverlap(a.bounds, b.bounds) &&
                        a.bounds.bottom <= b.bounds.top ->
                        CanvasRelationKind.ABOVE
                    xOverlap(a.bounds, b.bounds) &&
                        a.bounds.top >= b.bounds.bottom ->
                        CanvasRelationKind.BELOW
                    distance(a, b) < diag * 0.15f ->
                        CanvasRelationKind.NEAR
                    else -> null
                }
                if (kind != null) {
                    out.add(CanvasRelation(a.id, b.id, kind))
                }
            }
        }
        return out
    }

    internal fun contains(outer: Bounds, inner: Bounds): Boolean =
        inner.left >= outer.left && inner.top >= outer.top &&
            inner.right <= outer.right && inner.bottom <= outer.bottom

    private fun xOverlap(a: Bounds, b: Bounds): Boolean =
        min(a.right, b.right) > max(a.left, b.left)

    internal fun distance(a: CanvasObject, b: CanvasObject): Float {
        val dx = a.centroidX - b.centroidX
        val dy = a.centroidY - b.centroidY
        return sqrt(dx * dx + dy * dy)
    }

    private fun colorStep(a: Int, b: Int): Float {
        val dr = (red(a) - red(b)).toFloat()
        val dg = (green(a) - green(b)).toFloat()
        val db = (blue(a) - blue(b)).toFloat()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun red(p: Int): Int = (p shr 16) and 0xFF
    private fun green(p: Int): Int = (p shr 8) and 0xFF
    private fun blue(p: Int): Int = p and 0xFF
}

/**
 * Frame-to-frame identity tracking: fingerprint + motion prediction.
 * Identity survives movement and animation; ids are persistent for
 * the life of the tracker, velocity feeds the next prediction.
 */
class CanvasObjectTracker {
    private var previous: List<CanvasObject> = emptyList()
    private var previousTs: Long = 0L
    private var nextId: Long = 1L

    fun update(frame: CanvasFrame): CanvasFrame {
        val dtSec = if (previousTs > 0L && frame.timestampMs > previousTs) {
            (frame.timestampMs - previousTs) / 1000f
        } else {
            0f
        }
        val diag = sqrt(
            (frame.width * frame.width + frame.height * frame.height)
                .toFloat(),
        ).coerceAtLeast(1f)

        data class Pairing(val prev: Int, val next: Int, val score: Float)
        val pairings = ArrayList<Pairing>()
        previous.forEachIndexed { prevIndex, prev ->
            val predictedX = prev.centroidX + prev.velocityX * dtSec
            val predictedY = prev.centroidY + prev.velocityY * dtSec
            frame.objects.forEachIndexed { nextIndex, candidate ->
                val fpScore = LogoFingerprints.matchScore(
                    prev.fingerprint, candidate.fingerprint,
                )
                val dx = candidate.centroidX - predictedX
                val dy = candidate.centroidY - predictedY
                val proximity =
                    (1f - sqrt(dx * dx + dy * dy) / (diag * 0.5f))
                        .coerceIn(0f, 1f)
                val sizeSim = 1f - min(
                    1f,
                    abs(prev.areaPx - candidate.areaPx).toFloat() /
                        max(prev.areaPx, candidate.areaPx).coerceAtLeast(1),
                )
                val labelBonus = if (
                    prev.label != null && prev.label == candidate.label
                ) 0.1f else 0f
                val score = 0.6f * fpScore + 0.25f * proximity +
                    0.15f * sizeSim + labelBonus
                if (score >= 0.5f) {
                    pairings.add(Pairing(prevIndex, nextIndex, score))
                }
            }
        }
        pairings.sortByDescending { it.score }
        val matchedPrev = HashSet<Int>()
        val matchedNext = HashMap<Int, Int>()
        for (pairing in pairings) {
            if (pairing.prev in matchedPrev || pairing.next in matchedNext) {
                continue
            }
            matchedPrev.add(pairing.prev)
            matchedNext[pairing.next] = pairing.prev
        }

        val events = ArrayList<CanvasEvent>()
        val tracked = frame.objects.mapIndexed { index, candidate ->
            val prevIndex = matchedNext[index]
            if (prevIndex == null) {
                val fresh = candidate.copy(
                    id = nextId++,
                    seenCount = 1,
                    lastSeenMs = frame.timestampMs,
                )
                events.add(CanvasEvent(CanvasEventKind.APPEARED, fresh.id))
                fresh
            } else {
                val prev = previous[prevIndex]
                val dx = candidate.centroidX - prev.centroidX
                val dy = candidate.centroidY - prev.centroidY
                val moved = sqrt(dx * dx + dy * dy) > 8f
                val changed = prev.label != candidate.label ||
                    prev.role != candidate.role ||
                    abs(prev.areaPx - candidate.areaPx) >
                    prev.areaPx * 0.2f
                if (moved) {
                    events.add(
                        CanvasEvent(CanvasEventKind.MOVED, prev.id, dx, dy),
                    )
                }
                if (changed) {
                    events.add(CanvasEvent(CanvasEventKind.CHANGED, prev.id))
                }
                candidate.copy(
                    id = prev.id,
                    label = candidate.label ?: prev.label,
                    velocityX = if (dtSec > 0f) dx / dtSec else 0f,
                    velocityY = if (dtSec > 0f) dy / dtSec else 0f,
                    seenCount = prev.seenCount + 1,
                    lastSeenMs = frame.timestampMs,
                )
            }
        }
        previous.forEachIndexed { index, prev ->
            if (index !in matchedPrev) {
                events.add(CanvasEvent(CanvasEventKind.VANISHED, prev.id))
            }
        }
        previous = tracked
        previousTs = frame.timestampMs
        return frame.copy(
            objects = tracked,
            relations = CanvasObjectEngine.relations(
                tracked, frame.width, frame.height,
            ),
            events = events,
        )
    }
}

enum class CanvasActKind {
    /** Identity verified in the fresh frame: dispatch now. */
    DISPATCH,

    /** Not verified yet: re-segment/re-locate, bounded retries. */
    RESEGMENT,

    /** Retries exhausted: the judge/user decides, never blind act. */
    ASK_JUDGE,
}

data class CanvasActDecision(
    val kind: CanvasActKind,
    /** Fresh verified object when [kind] is DISPATCH. */
    val verified: CanvasObject?,
    /** Identity score of the best fresh match, 0..1. */
    val score: Float,
)

/**
 * Closed-loop identity verification (pure, seeing only): re-locate
 * the expected virtual node by fingerprint+label in a fresh frame,
 * require identity score and preview match. DISPATCH here means
 * "identity verified" — acting still needs an identity route in
 * the reflex layer; this engine never produces a tap point and
 * coordinates are never dispatched (zero-coordinate law).
 */
object CanvasClosedLoop {

    const val MAX_ATTEMPTS = 2

    fun decide(
        expected: VirtualNode,
        fresh: CanvasFrame,
        previewMatches: Boolean,
        attempt: Int = 0,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): CanvasActDecision {
        var best: CanvasObject? = null
        var bestScore = 0f
        for (candidate in fresh.objects) {
            val fpScore = LogoFingerprints.matchScore(
                expected.fingerprint, candidate.fingerprint,
            )
            val labelScore = when {
                expected.obj.label != null &&
                    expected.obj.label == candidate.label -> 1f
                expected.obj.label == null && candidate.label == null -> 0.7f
                else -> 0f
            }
            val idBonus = if (
                expected.obj.id != 0L && expected.obj.id == candidate.id
            ) 0.1f else 0f
            val score = (0.75f * fpScore + 0.25f * labelScore + idBonus)
                .coerceIn(0f, 1f)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        val verified = best != null &&
            bestScore >= CanvasObjectEngine.IDENTITY_THRESHOLD &&
            previewMatches
        return when {
            verified -> CanvasActDecision(
                CanvasActKind.DISPATCH, best, bestScore,
            )
            attempt < maxAttempts -> CanvasActDecision(
                CanvasActKind.RESEGMENT, null, bestScore,
            )
            else -> CanvasActDecision(
                CanvasActKind.ASK_JUDGE, null, bestScore,
            )
        }
    }

    /**
     * The verified object when identity + preview both cleared, for
     * the caller to act on via an identity route (focus navigation /
     * node identity). Seeing only: no bounds are handed out as an
     * input point, ever.
     */
    fun verifiedIdentity(decision: CanvasActDecision): CanvasObject? =
        if (decision.kind == CanvasActKind.DISPATCH) {
            decision.verified
        } else {
            null
        }
}
