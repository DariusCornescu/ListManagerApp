package com.darius.listmanager.data.learning

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MatchLearningStoreTest {
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("match_learning_test", Context.MODE_PRIVATE)
    private var user: Long? = 1L
    private var ids = 0

    /** A new instance over the same file is what a restarted process sees. */
    private fun store() = MatchLearningStore(prefs, { user }, { "batch-${++ids}" })

    @Test
    fun pickPositionsMapToTheirCounters() {
        assertEquals(
            listOf(
                MatchCounter.REVIEW_SELECTED_FIRST,
                MatchCounter.REVIEW_SELECTED_SECOND,
                MatchCounter.REVIEW_SELECTED_THIRD,
                MatchCounter.REVIEW_SELECTED_OTHER,
                MatchCounter.REVIEW_SELECTED_OTHER,
            ),
            (0..4).map(MatchCounter::selected),
        )
    }

    @Test
    fun countsFromSeveralThreadsAreAllKept() {
        val pool = Executors.newFixedThreadPool(8)
        repeat(400) { pool.execute { store().count(MatchCounter.AUTO_ADD) } }
        pool.shutdown()
        pool.awaitTermination(30, TimeUnit.SECONDS)

        assertEquals(400, store().read(1).counts["auto_add"])
    }

    @Test
    fun aClosedBatchKeepsItsIdAndNumbersAcrossARestart() {
        store().count(MatchCounter.AUTO_ADD)
        val first = store().closeBatch(1, "2.0.12")!!
        store().count(MatchCounter.AUTO_ADD)
        store().count(MatchCounter.UNKNOWN)

        assertEquals(first, store().closeBatch(1, "2.0.13"))
        assertEquals(mapOf("auto_add" to 1), first.counts)

        store().removeBatch(1, first.id)
        val next = store().closeBatch(1, "2.0.13")!!
        assertNotEquals(first.id, next.id)
        assertEquals(mapOf("auto_add" to 1, "unknown_count" to 1), next.counts)
    }

    @Test
    fun whatExceedsTheServerLimitGoesIntoTheNextBatch() {
        repeat(10_003) { store().count(MatchCounter.UNKNOWN) }

        val first = store().closeBatch(1, null)!!
        assertEquals(10_000, first.counts["unknown_count"])
        store().removeBatch(1, first.id)
        assertEquals(3, store().closeBatch(1, null)!!.counts["unknown_count"])
    }

    @Test
    fun accountsAreKeptApartAndNothingIsCountedSignedOut() {
        store().count(MatchCounter.AUTO_ADD)
        user = 2
        store().count(MatchCounter.UNKNOWN)
        user = null
        store().count(MatchCounter.AUTO_ADD)

        assertEquals(mapOf("auto_add" to 1), store().read(1).counts)
        assertEquals(mapOf("unknown_count" to 1), store().read(2).counts)
    }

    @Test
    fun aPhraseIsQueuedOncePerProductAndSurvivesARestart() {
        store().suggestAlias(7, "pâine albă")
        store().suggestAlias(7, "Paine  alba")
        store().suggestAlias(8, "pâine albă")

        assertEquals(
            listOf(PendingAlias(7, "pâine albă"), PendingAlias(8, "pâine albă")),
            store().read(1).aliases,
        )
    }

    @Test
    fun theOldestSuggestionIsDroppedPastTheLimit() {
        repeat(MatchLearningStore.MAX_ALIASES + 2) { store().suggestAlias(1, "fraza $it") }

        val queued = store().read(1).aliases
        assertEquals(MatchLearningStore.MAX_ALIASES, queued.size)
        assertEquals("fraza 2", queued.first().phrase)
    }

    @Test
    fun thereIsNoBatchWithNothingCounted() {
        assertNull(store().closeBatch(1, null))
    }
}
