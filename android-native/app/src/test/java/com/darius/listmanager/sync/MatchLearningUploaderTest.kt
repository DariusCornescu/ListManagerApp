package com.darius.listmanager.sync

import android.content.Context
import com.darius.listmanager.data.learning.MatchCounter
import com.darius.listmanager.data.learning.MatchLearningStore
import com.darius.listmanager.network.AliasSuggestionRequest
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.network.MatchMetricsRequest
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Response
import java.io.IOException
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MatchLearningUploaderTest {
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("match_upload_test", Context.MODE_PRIVATE)
    private var user: Long? = 1L
    private var online = true
    private var time = 1_000_000_000L
    private var ids = 0
    private val store = MatchLearningStore(prefs, { user }, { "batch-${++ids}" })

    private val sent = mutableListOf<MatchMetricsRequest>()
    private var status = 200
    private var errorBody = ""
    private var offlineError = false
    private var whileSending: () -> Unit = {}

    private val suggested = mutableListOf<AliasSuggestionRequest>()
    private val api = Proxy.newProxyInstance(
        ListManagerApi::class.java.classLoader,
        arrayOf(ListManagerApi::class.java),
    ) { _, method, args ->
        when (val request = args!![0]) {
            is MatchMetricsRequest -> sent += request
            is AliasSuggestionRequest -> suggested += request
            else -> error("Unexpected method: ${method.name}")
        }
        whileSending()
        if (offlineError) throw IOException("offline")
        answer()
    } as ListManagerApi

    private fun answer(): Response<Unit> =
        if (status == 200) Response.success(Unit) else Response.error(status, errorBody.toResponseBody())

    private fun flush() = runBlocking {
        MatchLearningUploader(store, api, { user }, { online }, { time }, "2.0.12-preview").flush()
    }

    private fun later() {
        time += MatchLearningUploader.COUNTER_INTERVAL_MS
    }

    @Test
    fun anAcceptedBatchIsSentOnce() {
        store.count(MatchCounter.AUTO_ADD)
        store.count(MatchCounter.REVIEW_SELECTED_SECOND)
        flush()
        later()
        flush()

        assertEquals(1, sent.size)
        assertEquals(1, sent[0].auto_add)
        assertEquals(1, sent[0].review_selected_second)
        assertEquals(0, sent[0].unknown_count)
        assertEquals("2.0.12-preview", sent[0].app_version)
    }

    @Test
    fun theRequestHoldsOnlyTheFieldsTheServerAccepts() {
        store.count(MatchCounter.UNKNOWN)
        flush()

        val fields = Gson().toJsonTree(sent.single()) as JsonObject
        assertEquals(
            setOf("batch_id", "app_version") + MatchCounter.values().map { it.key },
            fields.keySet(),
        )
    }

    @Test
    fun transientFailuresRetryTheSameBatchAndLaterCountsWaitForTheNext() {
        store.count(MatchCounter.AUTO_ADD)
        for (code in listOf(401, 408, 429, 500, 503)) {
            status = code
            flush()
            store.count(MatchCounter.UNKNOWN)
            later()
        }
        offlineError = true
        flush()
        later()
        offlineError = false
        status = 200
        flush()
        later()
        flush()

        val retried = sent.dropLast(1)
        assertEquals(7, retried.size)
        assertEquals(1, retried.toSet().size)
        assertEquals(1, retried[0].auto_add)
        assertEquals(0, retried[0].unknown_count)
        assertEquals(5, sent.last().unknown_count)
        assertEquals("batch-2", sent.last().batch_id)
    }

    @Test
    fun aRefusedBatchIsDropped() {
        for (code in listOf(400, 403, 404, 409, 422)) {
            status = code
            store.count(MatchCounter.AUTO_ADD)
            flush()
            assertNull("kept after $code", store.read(1).batch)
            later()
        }
        assertEquals(5, sent.size)
    }

    @Test
    fun aServerWithoutTheseRoutesYetLosesNothing() {
        store.count(MatchCounter.AUTO_ADD)
        store.suggestAlias(7, "unu")
        status = 404
        errorBody = """{"detail":"Not Found"}"""
        flush()
        assertEquals("batch-1", store.read(1).batch?.id)
        assertEquals(1, store.read(1).aliases.size)

        errorBody = """{"detail":"Product not found"}"""
        flush()
        assertEquals(0, store.read(1).aliases.size)
    }

    @Test
    fun countsMadeDuringASendGoIntoTheNextBatch() {
        store.count(MatchCounter.AUTO_ADD)
        whileSending = {
            whileSending = {}
            store.count(MatchCounter.AUTO_ADD_UNDO)
        }
        flush()
        later()
        flush()

        assertEquals(listOf(1, 0), sent.map { it.auto_add })
        assertEquals(listOf(0, 1), sent.map { it.auto_add_undo })
    }

    @Test
    fun countersGoAtMostOnceInFifteenMinutes() {
        store.count(MatchCounter.AUTO_ADD)
        flush()
        store.count(MatchCounter.AUTO_ADD)
        time += MatchLearningUploader.COUNTER_INTERVAL_MS - 1
        flush()
        assertEquals(1, sent.size)

        time += 1
        flush()
        assertEquals(2, sent.size)
    }

    @Test
    fun nothingIsSentOfflineOrSignedOut() {
        store.count(MatchCounter.AUTO_ADD)
        online = false
        flush()
        online = true
        user = null
        flush()

        assertEquals(0, sent.size)
    }

    @Test
    fun anotherAccountNeverSendsWhatThisOneCounted() {
        store.count(MatchCounter.AUTO_ADD)
        user = 2
        flush()
        assertEquals(0, sent.size)

        user = 1
        flush()
        assertEquals(1, sent.single().auto_add)
    }

    @Test
    fun suggestionsGoOldestFirstWithoutWaitingForTheCounterInterval() {
        store.suggestAlias(7, "unu")
        flush()
        store.suggestAlias(8, "doi")
        flush()

        assertEquals(
            listOf(AliasSuggestionRequest(7, "unu"), AliasSuggestionRequest(8, "doi")),
            suggested,
        )
        assertEquals(0, store.read(1).aliases.size)
    }

    @Test
    fun aSuggestionThatHasToWaitHoldsTheQueueAndARefusedOneDoesNot() {
        store.suggestAlias(7, "unu")
        store.suggestAlias(8, "doi")
        for (code in listOf(401, 408, 429, 500)) {
            status = code
            flush()
        }
        offlineError = true
        flush()
        assertEquals(List(5) { AliasSuggestionRequest(7, "unu") }, suggested)
        assertEquals(2, store.read(1).aliases.size)

        offlineError = false
        for (code in listOf(404, 409, 422)) {
            store.suggestAlias(9, "trei $code")
        }
        status = 409
        flush()
        assertEquals(0, store.read(1).aliases.size)
        assertEquals(10, suggested.size)
    }

    @Test
    fun suggestionsStayWithTheAccountThatMadeThem() {
        store.suggestAlias(7, "unu")
        store.suggestAlias(8, "doi")
        // Someone else signs in while the first one is on the wire.
        whileSending = { user = 2 }
        flush()
        flush()

        assertEquals(1, suggested.size)
        assertEquals(1, store.read(1).aliases.size)
    }

    @Test
    fun aVersionNameIsReducedToWhatTheServerTakes() {
        assertEquals("2.0.12-preview", MatchLearningUploader.versionOf("2.0.12-preview"))
        assertEquals("2.0beta", MatchLearningUploader.versionOf("2.0 (beta)"))
        assertNull(MatchLearningUploader.versionOf("  "))
    }
}
