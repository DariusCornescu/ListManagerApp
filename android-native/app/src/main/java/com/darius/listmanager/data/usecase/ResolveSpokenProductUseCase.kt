package com.darius.listmanager.data.usecase

import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.repository.ProductRepository
import com.darius.listmanager.util.AutoAddPolicy
import com.darius.listmanager.util.CatalogMatch
import com.darius.listmanager.util.MatchStats
import com.darius.listmanager.util.PhraseSegmenter
import com.darius.listmanager.util.ProductRanker
import com.darius.listmanager.util.QueryVariants
import com.darius.listmanager.util.RankedProduct
import com.darius.listmanager.util.ScoringWeights
import com.darius.listmanager.util.SensitiveLog
import com.darius.listmanager.util.SpokenQuantity
import com.darius.listmanager.util.TextNorm
import com.darius.listmanager.data.embedding.EmbeddingModel
import com.darius.listmanager.data.repository.ProductEmbeddingRepository
import com.darius.listmanager.util.EmbeddingSearch
import com.darius.listmanager.util.VectorMath
import com.darius.listmanager.util.PreparedCatalog
import com.darius.listmanager.util.PreparedCatalogCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed class ResolveResult {
    /**
     * High confidence match - auto-add to session
     */
    data class AutoAdd(val product: ProductEntity, val score: Double) : ResolveResult()

    /**
     * Medium confidence - show suggestions to user
     */
    data class Suggestions(val products: List<RankedProduct>) : ResolveResult()

    /**
     * Low confidence - store as unknown
     */
    data class Unknown(val spokenText: String) : ResolveResult()
}

/**
 * Use case for resolving spoken product text to actual products
 *
 * Decision thresholds:
 * - >= 0.82: Auto-add (high confidence), when no other product is within 0.05 and the
 *   product accounts for everything that was said ([AutoAddPolicy])
 * - >= 0.60: Auto-add when it is the only product with every word said; otherwise show
 *   suggestions (medium confidence)
 * - below, when some product has every word said: show suggestions
 * - >= 0.50 and at least 0.20 ahead of the runner-up: show suggestions (a clear leader)
 * - otherwise: Store as unknown (low confidence)
 */
class ResolveSpokenProductUseCase(
    private val productRepository: ProductRepository,
    private val embeddingModel: EmbeddingModel? = null,
    private val embeddingRepository: ProductEmbeddingRepository? = null,
    // Scoring the whole catalog takes seconds on a phone, so callers on the main
    // thread must not run it themselves.
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    companion object {
        private const val SUGGESTIONS_THRESHOLD = 0.60
        // A one-letter slip in a short name ("meri" for "Mere") scores about 0.5, yet the right
        // product still stands far ahead of every other. Asking costs one tap; filing it as
        // unknown loses it. Measured on the real catalog (1,000 noisy phrases): 26 of the 27
        // phrases this rescues have the right product first, and when the product is missing
        // it adds about one prompt in 80.
        private const val CLEAR_LEADER_THRESHOLD = 0.50
        private const val CLEAR_LEADER_MARGIN = 0.20
        private const val MAX_SUGGESTIONS = 5
        private const val EMB_TOP_K = 10
        // Timings only, never the spoken text, so it is safe in release logs.
        private const val TIMING_TAG = "DictationTiming"

        private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000
        // Minimum fuzzy score for a word-window to be cut out as its own product
        // during multi-product segmentation. Tunable.
        private const val SEGMENT_THRESHOLD = 0.62
        private const val SEGMENT_MAX_WINDOW = 7

        internal fun mergeAdjacentAutoAdds(
            results: List<Pair<String, ResolveResult>>,
        ): List<Pair<String, ResolveResult>> {
            val merged = mutableListOf<Pair<String, ResolveResult>>()
            for ((segment, result) in results) {
                val previous = merged.lastOrNull()
                val previousMatch = previous?.second as? ResolveResult.AutoAdd
                val currentMatch = result as? ResolveResult.AutoAdd
                val sameProduct = previousMatch != null && currentMatch != null &&
                    previousMatch.product.id == currentMatch.product.id
                if (sameProduct && !SpokenQuantity.hasExplicitPrefix(segment)) {
                    val bestMatch = if (currentMatch.score > previousMatch.score) {
                        currentMatch
                    } else {
                        previousMatch
                    }
                    merged[merged.lastIndex] = "${previous.first} $segment" to bestMatch
                } else {
                    merged += segment to result
                }
            }
            return merged
        }

        /**
         * Split an utterance into the products said in it, scoring word windows against
         * [catalog]. Each window is scored only against the products sharing a word with it
         * ([candidatesOnly]), which cuts utterances like scoring the whole catalog does, at a
         * fraction of the cost.
         */
        internal fun segment(
            spokenText: String,
            catalog: PreparedCatalog,
            candidatesOnly: Boolean = true,
            stats: MatchStats? = null,
        ): List<String> = parts(spokenText, catalog, candidatesOnly, stats).map { it.text }

        private fun parts(
            spokenText: String,
            catalog: PreparedCatalog,
            candidatesOnly: Boolean = true,
            stats: MatchStats? = null,
        ): List<PhraseSegmenter.Part> {
            val whole = listOf(PhraseSegmenter.Part(spokenText, matched = false, continues = false))
            if (catalog.products.isEmpty()) return whole
            // The segmenter asks about some windows more than once.
            val matches = HashMap<String, CatalogMatch?>()
            fun matchOf(window: String): CatalogMatch? =
                if (window in matches) matches[window]
                else ProductRanker.bestMatch(window, catalog, ScoringWeights(), candidatesOnly, stats)
                    .also { matches[window] = it }
            return PhraseSegmenter.parts(
                text = spokenText,
                threshold = SEGMENT_THRESHOLD,
                maxWindow = SEGMENT_MAX_WINDOW,
                strays = { window, word, rest ->
                    val product = matchOf(window)?.product
                    product != null && !product.mentions(word) &&
                        matchOf(rest)?.product?.product?.id == product.product.id
                },
                isOneProduct = { window -> AutoAddPolicy.isInOneProduct(window, catalog) },
            ) { window ->
                matchOf(window)?.score ?: 0.0
            }.ifEmpty { whole }
        }
    }

    /**
     * Resolve a spoken phrase that may contain SEVERAL products said in one
     * breath ("lalele pâine albă ouă"). Segments the phrase against the local
     * catalog, then resolves each segment individually. Returns (segmentText,
     * result) pairs. A single-product phrase yields a one-element list, so this
     * is a safe superset of [execute].
     */
    suspend fun resolveMultiple(
        spokenText: String,
        alternatives: List<String> = emptyList()
    ): List<Pair<String, ResolveResult>> = withContext(computeDispatcher) {
        val started = System.nanoTime()
        segmentAndResolve(spokenText, alternatives).also {
            android.util.Log.d(TIMING_TAG, "Resolved ${it.size} part(s) in ${elapsedMs(started)} ms")
        }
    }

    /**
     * Prepare the local catalog ahead of the first phrase, so the first dictation does not
     * pay for it. Safe to call again: an unchanged catalog is not prepared twice.
     */
    suspend fun warmUp() = withContext(computeDispatcher) {
        val started = System.nanoTime()
        val size = preparedLocalCatalog().products.size
        android.util.Log.d(TIMING_TAG, "Prepared $size products in ${elapsedMs(started)} ms")
    }

    /** The whole local catalog, prepared once per catalog version. Never touches the network. */
    private suspend fun preparedLocalCatalog(): PreparedCatalog {
        val localProducts = try {
            productRepository.getAllLocal()
        } catch (e: Exception) {
            android.util.Log.e("ResolveUseCase", "getAllLocal failed: ${e.message}", e)
            emptyList()
        }
        return PreparedCatalogCache.get(localProducts)
    }

    private suspend fun segmentAndResolve(
        spokenText: String,
        alternatives: List<String>
    ): List<Pair<String, ResolveResult>> {
        if (spokenText.isBlank()) {
            return listOf(spokenText to ResolveResult.Unknown(spokenText))
        }

        val started = System.nanoTime()
        // Prepared and indexed once per catalog; each word window below is scored against it.
        val catalog = preparedLocalCatalog()
        val stats = MatchStats()
        val segments = parts(spokenText, catalog, stats = stats)

        android.util.Log.d(
            TIMING_TAG,
            "Segmented into ${segments.size} part(s) in ${elapsedMs(started)} ms " +
                "(${stats.windows} windows, ${stats.wholeCatalog} against the whole catalog)",
        )
        SensitiveLog.d("ResolveUseCase", "Segmented utterance into ${segments.size} part(s)") {
            "Segmented '$spokenText' -> ${segments.map { it.text }}"
        }
        // N-best alternatives are alternate transcripts of the WHOLE utterance, so
        // they only align with a single-product utterance. When the phrase splits
        // into several products, resolve each segment on its own.
        val resolved = if (segments.size == 1) {
            listOf(segments.first().text to execute(segments.first().text, alternatives))
        } else {
            resolveParts(segments, alternatives)
        }
        return mergeAdjacentAutoAdds(resolved)
    }

    /**
     * Resolve each part, minding words that matched nothing next to a product: "lapte" in
     * "lapte de cocos" is not the milk of the catalog, and "covor baie 75cm" is not a rug of
     * another size.
     */
    private suspend fun resolveParts(
        parts: List<PhraseSegmenter.Part>,
        alternatives: List<String>,
    ): List<Pair<String, ResolveResult>> {
        val resolved = mutableListOf<Pair<String, ResolveResult>>()
        var at = 0
        while (at < parts.size) {
            val part = parts[at]
            val after = parts.getOrNull(at + 1)?.takeIf { part.matched && !it.matched && it.continues }
            if (after != null) {
                // Alternatives are transcripts of the whole utterance, so they fit only all of it.
                val together = "${part.text} ${after.text}"
                val asOne = resolveTogether(part, after, execute(together, alternatives.takeIf { parts.size == 2 }.orEmpty()))
                resolved += asOne?.let { listOf(together to it) }
                    ?: listOf(part.text to askAbout(part.text), after.text to execute(after.text))
                at += 2
                continue
            }
            val next = parts.getOrNull(at + 1)?.takeIf { !part.matched && it.matched && it.continues }
            if (next != null && isAmount(part.text)) {
                // "500ml cola": names have the amount last.
                val together = "${next.text} ${part.text}"
                val asOne = execute(together, alternatives.takeIf { parts.size == 2 }.orEmpty())
                resolved += together to if (asOne is ResolveResult.Unknown) askAbout(next.text) else asOne
                at += 2
                continue
            }
            val result = execute(part.text)
            val strangeStart = result is ResolveResult.AutoAdd && part.continues && !parts[at - 1].matched &&
                !AutoAddPolicy.startsLike(SpokenQuantity.productText(part.text), result.product)
            // "fasole verde" without green beans in the catalog must not add the green tea.
            resolved += part.text to if (strangeStart) askAbout(part.text) else result
            at++
        }
        return resolved
    }

    /**
     * What a product and the unmatched words after it are as one, or null when no product has
     * those words, so they may be another product: "lapte lalele".
     */
    private suspend fun resolveTogether(
        part: PhraseSegmenter.Part,
        after: PhraseSegmenter.Part,
        together: ResolveResult,
    ): ResolveResult? {
        val offered = (together as? ResolveResult.Suggestions)?.products.orEmpty()
        return when {
            together is ResolveResult.AutoAdd -> together
            offered.any { AutoAddPolicy.hasEveryWord(after.text, it.product) } -> together
            isAmount(after.text) -> if (offered.isEmpty()) askAbout(part.text) else together
            else -> null
        }
    }

    private fun isAmount(text: String): Boolean =
        TextNorm.joinUnits(TextNorm.normalize(text)).split(' ').all { word -> word.firstOrNull()?.isDigit() == true }

    /** [execute] for a phrase that must not be added without asking. */
    private suspend fun askAbout(segment: String): ResolveResult =
        withContext(computeDispatcher) { resolve(segment, emptyList(), mayAdd = false) }

    suspend fun execute(
        spokenText: String,
        alternatives: List<String> = emptyList()
    ): ResolveResult = withContext(computeDispatcher) {
        resolve(spokenText, alternatives)
    }

    private suspend fun resolve(
        spokenText: String,
        alternatives: List<String>,
        mayAdd: Boolean = true,
    ): ResolveResult {
        if (spokenText.isBlank()) {
            return ResolveResult.Unknown(spokenText)
        }

        // Recognizer N-best: the primary transcript plus any alternate hypotheses.
        // Blank/duplicate guesses are dropped; a single hypothesis reproduces the
        // old single-transcript behavior exactly.
        val hypotheses = (listOf(spokenText) + alternatives)
            .map { SpokenQuantity.productText(it) }
            .filter { it.isNotEmpty() }
            .distinct()

        android.util.Log.d("ResolveUseCase", "=== Starting Resolution ===")
        SensitiveLog.d("ResolveUseCase", "Prepared ${hypotheses.size} hypothesis/hypotheses") {
            "Hypotheses: $hypotheses"
        }

        // Step 1+2: gather FTS candidates for EVERY hypothesis (union), so the
        // right product can still be found when the top guess is garbled.
        val ftsResults = hypotheses.flatMap { hypothesis ->
            val ftsQuery = QueryVariants.toFtsQuery(QueryVariants.generate(hypothesis))
            try {
                productRepository.searchFtsRaw(ftsQuery)
            } catch (e: Exception) {
                SensitiveLog.e("ResolveUseCase", "FTS query failed", e) {
                    "FTS query failed for '$hypothesis': ${e.message}"
                }
                emptyList()
            }
        }.distinctBy { it.id }

        android.util.Log.d("ResolveUseCase", "FTS returned ${ftsResults.size} products across ${hypotheses.size} hypotheses")

        // Step 3: If FTS returns nothing, rank the local catalog. It used to be downloaded
        // again from the server here, while the person waited for the result.
        val fullCatalog = if (ftsResults.isEmpty()) {
            android.util.Log.d("ResolveUseCase", "FTS empty, ranking the local catalog")
            preparedLocalCatalog()
        } else {
            null
        }

        android.util.Log.d("ResolveUseCase", "Candidate products: ${fullCatalog?.products?.size ?: ftsResults.size}")

        // Step 3.5: Semantic retrieval (hybrid). If no model/vectors, this is a no-op.
        var embeddingScores: Map<Long, Double> = emptyMap()
        var embeddingCandidates: List<ProductEntity> = emptyList()
        val queryVec = embeddingModel?.embed(spokenText)
        if (queryVec != null && embeddingRepository != null) {
            val cached = embeddingRepository.getAllForVersion(EmbeddingModel.MODEL_VERSION)
            if (cached.isNotEmpty()) {
                embeddingScores = cached.associate { (id, vec) ->
                    id to VectorMath.cosineSimilarity(queryVec, vec).toDouble()
                }
                val topIds = EmbeddingSearch.topK(queryVec, cached, EMB_TOP_K).map { it.productId }.toSet()
                if (topIds.isNotEmpty()) {
                    val localById = productRepository.getAllLocal().associateBy { it.id }
                    embeddingCandidates = topIds.mapNotNull { localById[it] }
                }
            }
        }

        // Step 4: Rank products across all hypotheses (fuzzy + embedding), keeping
        // each product's best score so a bad top guess can't bury a good match.
        // The local catalog already holds every embedding candidate.
        val rankedProducts = if (fullCatalog != null) {
            if (fullCatalog.products.isEmpty()) {
                android.util.Log.d("ResolveUseCase", "No candidates -> Unknown")
                return ResolveResult.Unknown(spokenText)
            }
            rankLocalCatalog(hypotheses, fullCatalog, embeddingScores, embeddingCandidates)
        } else {
            val allCandidates = (ftsResults + embeddingCandidates).distinctBy { it.id }
            ProductRanker.rankAcross(hypotheses, allCandidates, embeddingScores)
        }
        android.util.Log.d("ResolveUseCase", "Ranked ${rankedProducts.size} products")

        rankedProducts.take(5).forEach {
            SensitiveLog.d("ResolveUseCase", "Candidate score: ${it.score}") {
                "  ${it.product.name}: ${it.score}"
            }
        }

        if (rankedProducts.isEmpty()) {
            android.util.Log.d("ResolveUseCase", "No ranked products -> Unknown")
            return ResolveResult.Unknown(spokenText)
        }

        // Step 5: Make decision based on top score
        val topMatch = rankedProducts.first()
        SensitiveLog.d("ResolveUseCase", "Top match score: ${topMatch.score}") {
            "Top match: ${topMatch.product.name} = ${topMatch.score}"
        }

        val runnerUp = rankedProducts.getOrNull(1)?.score
        // Needs a real runner-up: a lone weak candidate has nothing to stand clear of.
        val clearLeader = runnerUp != null &&
            topMatch.score >= CLEAR_LEADER_THRESHOLD &&
            topMatch.score - runnerUp >= CLEAR_LEADER_MARGIN

        val catalog = fullCatalog ?: preparedLocalCatalog()
        val complete = AutoAddPolicy.withEveryWord(hypotheses.first(), catalog)
        val sure = mayAdd && AutoAddPolicy.sureMatch(rankedProducts, hypotheses, catalog, complete) != null

        return when {
            sure -> {
                android.util.Log.d("ResolveUseCase", "Decision: AutoAdd (${topMatch.score})")
                ResolveResult.AutoAdd(topMatch.product, topMatch.score)
            }
            topMatch.score >= SUGGESTIONS_THRESHOLD || clearLeader || complete.isNotEmpty() -> {
                android.util.Log.d("ResolveUseCase", "Decision: Suggestions (${topMatch.score}, clear leader: $clearLeader)")
                val (fitting, others) = rankedProducts.partition { it.product.id in complete }
                val suggestions = (fitting + others).take(MAX_SUGGESTIONS)
                ResolveResult.Suggestions(suggestions)
            }
            else -> {
                android.util.Log.d("ResolveUseCase", "Decision: Unknown (${topMatch.score} < $SUGGESTIONS_THRESHOLD)")
                ResolveResult.Unknown(spokenText)
            }
        }
    }

    /**
     * Scoring every product takes far longer than scoring those the word index gives for
     * the phrase, so they go first. The whole catalog is scored when none of them is good
     * enough to be shown: the index can miss a product whose words were all misheard.
     */
    private fun rankLocalCatalog(
        hypotheses: List<String>,
        catalog: PreparedCatalog,
        embeddingScores: Map<Long, Double>,
        embeddingCandidates: List<ProductEntity>,
    ): List<RankedProduct> {
        val indexed = ProductRanker.rankCandidates(
            hypotheses, catalog, embeddingScores, embeddingCandidates.map { it.id }.toSet(),
        )
        val found = indexed.isNotEmpty() && indexed.first().score >= SUGGESTIONS_THRESHOLD
        return if (found) indexed else ProductRanker.rankAcross(hypotheses, catalog, embeddingScores)
    }
}
