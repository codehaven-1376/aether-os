package com.aetheros.vision

import com.aetheros.common.Bounds
import com.aetheros.common.Lane
import com.aetheros.common.WorkerMesh
import java.util.PriorityQueue
import kotlin.math.sqrt

/** Result of resolving a spoken description to one element. */
data class GroundingResult(
    val element: EyeElement?,
    val score: Float,
    /** True when meaning was too unclear to tap; ask, never guess. */
    val needsClarification: Boolean,
    /** Best few candidates, for a clarification question. */
    val candidates: List<EyeElement>,
    /** Runner-up score; score - secondScore is the grounding margin. */
    val secondScore: Float = 0f,
    /** Elements that reached exact scoring after prefiltering. */
    val candidateCount: Int = 0,
)

/**
 * L5 grounding: a spoken description ("ammi wali chat", "settings wala
 * button", "the blue send icon" text part) resolved to the best
 * [EyeElement] by semantic similarity — the same hashed word/bigram/
 * char-ngram embedding approach as the intent classifier, self-contained
 * here. Exact/contained text scores highest; below [MIN_SCORE], or when
 * the top two are too close, it asks instead of guessing a tap.
 * Pure Kotlin, unit-tested.
 *
 * Scale path: at lacs of elements (100,000+) brute force would run a
 * full cosine per element per question. [GroundingIndex]
 * prefilters exactly instead — a token inverted index plus a sparse
 * feature inverted index over word/bigram/char-ngram features (only
 * elements sharing a feature with the query can score non-zero, and
 * their exact dot product is accumulated from posting lists), plus a
 * [SpatialIndex] for focus-region queries. A bounded top-k heap keeps
 * selection O(candidates log k). Results match brute force on test
 * sets, including zero-score fillers and tie order.
 */
object EyeGrounding {

    const val MIN_SCORE = 0.45f
    const val MIN_MARGIN = 0.05f

    /** Above this many elements, resolve through the index. */
    const val INDEX_THRESHOLD = 1_024

    fun resolve(description: String, elements: List<EyeElement>): GroundingResult {
        if (elements.size > INDEX_THRESHOLD) {
            return GroundingIndex(elements).resolve(description)
        }
        val query = normalize(description)
        if (query.isBlank() || elements.isEmpty()) {
            return GroundingResult(null, 0f, true, emptyList())
        }
        val querySparse = embedSparse(query)
        val scored = elements
            .mapIndexed { index, element ->
                Scored(index, element, score(query, querySparse, element))
            }
            .sortedWith(SCORED_ORDER)
        return resultFrom(scored, candidateCount = elements.size)
    }

    /**
     * Index build fanned out over the worker mesh in position shards
     * (normalise + sparse-embed per element), deterministic merge,
     * then one exact prefiltered resolve.
     */
    suspend fun resolveParallel(
        description: String,
        elements: List<EyeElement>,
        mesh: WorkerMesh,
        lane: Lane = Lane.HIGH,
    ): GroundingResult {
        if (elements.size <= INDEX_THRESHOLD) {
            return resolve(description, elements)
        }
        return GroundingIndex.buildParallel(elements, mesh, lane)
            .resolve(description)
    }

    internal data class Scored(
        val index: Int,
        val element: EyeElement,
        val score: Float,
    )

    /** Best first; original order breaks ties, as brute force did. */
    internal val SCORED_ORDER: Comparator<Scored> =
        compareByDescending<Scored> { it.score }.thenBy { it.index }

    internal fun resultFrom(
        top: List<Scored>,
        candidateCount: Int,
    ): GroundingResult {
        val best = top.first()
        val secondScore = top.getOrNull(1)?.score ?: 0f
        val unsure = best.score < MIN_SCORE ||
            (best.score - secondScore < MIN_MARGIN && best.score < 0.8f)
        return GroundingResult(
            element = if (unsure) null else best.element,
            score = best.score,
            needsClarification = unsure,
            candidates = top.take(3).map { it.element },
            secondScore = secondScore,
            candidateCount = candidateCount,
        )
    }

    internal fun containment(query: String, label: String): Float = when {
        label.isBlank() -> 0f
        label == query -> 1.0f
        label.contains(query) || query.contains(label) -> 0.95f
        else -> 0f
    }

    internal fun finalScore(
        query: String,
        label: String,
        semantic: Float,
        confidence: Float,
    ): Float =
        maxOf(containment(query, label), semantic) *
            (0.7f + 0.3f * confidence)

    private fun score(
        query: String,
        querySparse: Map<String, Float>,
        element: EyeElement,
    ): Float {
        val label = normalize(element.text)
        if (label.isBlank()) return 0f
        val semantic = sparseDot(querySparse, embedSparse(label))
        // Tree elements are exact; OCR carries recognizer confidence.
        return finalScore(query, label, semantic, element.confidence)
    }

    internal fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    internal fun tokens(normalized: String): List<String> =
        normalized.split(' ').filter { it.isNotBlank() }

    /**
     * Sparse feature embedding: word unigrams (2.0), bigrams (1.5)
     * and char 3-5-grams (0.5), L2-normalised, keyed by the feature
     * itself — no hashing, so no collisions. An element sharing no
     * feature with the query has cosine exactly 0, which is what
     * makes inverted-index prefiltering exact, not approximate, and
     * keeps candidate sets tiny at lacs of elements.
     */
    internal fun embedSparse(normalized: String): Map<String, Float> {
        if (normalized.isBlank()) return emptyMap()
        val features = HashMap<String, Float>()
        fun add(feature: String, weight: Float) {
            features[feature] = (features[feature] ?: 0f) + weight
        }
        val tokens = tokens(normalized)
        tokens.forEach { add("w:$it", 2.0f) }
        for (i in 0 until tokens.size - 1) {
            add("b:${tokens[i]} ${tokens[i + 1]}", 1.5f)
        }
        val padded = "  $normalized  "
        for (n in 3..5) {
            for (i in 0..padded.length - n) {
                add("c:${padded.substring(i, i + n)}", 0.5f)
            }
        }
        var norm = 0.0
        for (value in features.values) norm += value.toDouble() * value
        norm = sqrt(norm)
        if (norm <= 0.0) return emptyMap()
        return features.mapValues { (_, value) -> (value / norm).toFloat() }
    }

    internal fun sparseDot(
        a: Map<String, Float>,
        b: Map<String, Float>,
    ): Float {
        val (small, large) = if (a.size <= b.size) a to b else b to a
        var dot = 0f
        for ((feature, value) in small) {
            dot += value * (large[feature] ?: 0f)
        }
        return dot // both L2-normalised
    }
}

/**
 * Reusable grounding index over one frame's elements: token inverted
 * index, sparse feature inverted index, and a spatial grid.
 * Build once per frame (parallel at scale), resolve many descriptions
 * against it. Exact scoring touches only prefiltered candidates.
 */
class GroundingIndex private constructor(
    private val elements: List<EyeElement>,
    private val labels: List<String>,
    private val sparse: List<Map<String, Float>>,
    screenWidth: Int,
    screenHeight: Int,
) {
    constructor(
        elements: List<EyeElement>,
        screenWidth: Int = deriveWidth(elements),
        screenHeight: Int = deriveHeight(elements),
    ) : this(
        elements,
        elements.map { EyeGrounding.normalize(it.text) },
        elements.map { EyeGrounding.embedSparse(EyeGrounding.normalize(it.text)) },
        screenWidth,
        screenHeight,
    )

    private val tokenIndex: Map<String, List<Int>> = run {
        val index = HashMap<String, MutableList<Int>>()
        labels.forEachIndexed { id, label ->
            for (token in EyeGrounding.tokens(label).toSet()) {
                index.getOrPut(token) { ArrayList() }.add(id)
            }
        }
        index
    }

    /** feature -> (element id, sparse value) postings, id order. */
    private val featureIndex: Map<String, List<Pair<Int, Float>>> = run {
        val index = HashMap<String, MutableList<Pair<Int, Float>>>()
        sparse.forEachIndexed { id, features ->
            for ((feature, value) in features) {
                index.getOrPut(feature) { ArrayList() }.add(id to value)
            }
        }
        index
    }

    val spatialIndex: SpatialIndex<EyeElement> =
        SpatialIndex.fromElements(elements, screenWidth, screenHeight)

    val size: Int get() = elements.size

    /**
     * Exact resolve. [focusRectPerMille], when given, restricts
     * candidates to elements intersecting that per-mille region via
     * the spatial grid (e.g. "the send button at the bottom").
     */
    fun resolve(
        description: String,
        focusRectPerMille: Bounds? = null,
    ): GroundingResult {
        val query = EyeGrounding.normalize(description)
        if (query.isBlank() || elements.isEmpty()) {
            return GroundingResult(null, 0f, true, emptyList())
        }
        val querySparse = EyeGrounding.embedSparse(query)

        val focusIds: Set<Int>? = focusRectPerMille?.let { rect ->
            spatialIndex.inRect(rect).map { it.id.toInt() }.toHashSet()
        }
        if (focusIds != null && focusIds.isEmpty()) {
            return GroundingResult(
                null, 0f, true, emptyList(), candidateCount = 0,
            )
        }

        // Candidate generation: token postings + feature postings.
        // Semantic dot products accumulate from posting lists, so an
        // element sharing no feature with the query is never touched
        // and its cosine is exactly 0.
        val semantic = HashMap<Int, Float>()
        for ((feature, queryValue) in querySparse) {
            val postings = featureIndex[feature] ?: continue
            for ((id, value) in postings) {
                if (focusIds != null && id !in focusIds) continue
                semantic[id] = (semantic[id] ?: 0f) + queryValue * value
            }
        }
        val candidateIds = HashSet<Int>(semantic.keys)
        for (token in EyeGrounding.tokens(query).toSet()) {
            val postings = tokenIndex[token] ?: continue
            for (id in postings) {
                if (focusIds == null || id in focusIds) candidateIds.add(id)
            }
        }
        if (focusIds != null) {
            // Small focus region: score it directly, still exact.
            candidateIds.addAll(focusIds)
        }

        // Bounded top-k heap (k=3): selection never sorts the frame.
        val top = TopK(3)
        for (id in candidateIds) {
            val element = elements[id]
            val label = labels[id]
            val score = if (label.isBlank()) {
                0f
            } else {
                EyeGrounding.finalScore(
                    query, label, semantic[id] ?: 0f, element.confidence,
                )
            }
            top.offer(EyeGrounding.Scored(id, element, score))
        }
        // Zero-score fillers: non-candidates score exactly 0 and keep
        // original order, matching brute-force stable sorting even
        // when every candidate scored negative.
        var fillerId = 0
        var fillers = 0
        while (fillers < 3 && fillerId < elements.size) {
            if (fillerId !in candidateIds &&
                (focusIds == null || fillerId in focusIds)
            ) {
                top.offer(
                    EyeGrounding.Scored(fillerId, elements[fillerId], 0f),
                )
                fillers++
            }
            fillerId++
        }
        return EyeGrounding.resultFrom(
            top.sorted(),
            candidateCount = candidateIds.size,
        )
    }

    /** Bounded heap keeping the best [k] under [EyeGrounding.SCORED_ORDER]. */
    private class TopK(private val k: Int) {
        // Worst of the kept set at the head.
        private val heap = PriorityQueue<EyeGrounding.Scored>(
            k,
            compareBy<EyeGrounding.Scored> { it.score }
                .thenByDescending { it.index },
        )

        fun offer(scored: EyeGrounding.Scored) {
            if (heap.size < k) {
                heap.add(scored)
                return
            }
            val worst = heap.peek() ?: return
            val better = scored.score > worst.score ||
                (scored.score == worst.score && scored.index < worst.index)
            if (better) {
                heap.poll()
                heap.add(scored)
            }
        }

        fun sorted(): List<EyeGrounding.Scored> =
            heap.sortedWith(EyeGrounding.SCORED_ORDER)
    }

    companion object {
        private fun deriveWidth(elements: List<EyeElement>): Int =
            maxOf(elements.maxOfOrNull { it.bounds.right } ?: 0, 1)

        private fun deriveHeight(elements: List<EyeElement>): Int =
            maxOf(elements.maxOfOrNull { it.bounds.bottom } ?: 0, 1)

        /**
         * Parallel build: normalise + sparse-embed fanned out over
         * the mesh in position shards, index-ordered deterministic
         * merge. The resulting index resolves identically to the
         * sequential constructor.
         */
        suspend fun buildParallel(
            elements: List<EyeElement>,
            mesh: WorkerMesh,
            lane: Lane = Lane.HIGH,
            screenWidth: Int = deriveWidth(elements),
            screenHeight: Int = deriveHeight(elements),
        ): GroundingIndex {
            val prepared = mesh.mapParallel(elements, lane) { element ->
                val label = EyeGrounding.normalize(element.text)
                label to EyeGrounding.embedSparse(label)
            }
            return GroundingIndex(
                elements = elements,
                labels = prepared.map { it.first },
                sparse = prepared.map { it.second },
                screenWidth = screenWidth,
                screenHeight = screenHeight,
            )
        }
    }
}
