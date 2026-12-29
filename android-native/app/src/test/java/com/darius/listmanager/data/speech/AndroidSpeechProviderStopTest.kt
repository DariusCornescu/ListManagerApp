package com.darius.listmanager.data.speech

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration

/** What was said must survive the Stop button and a recognizer that gives up mid-phrase. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidSpeechProviderStopTest {

    private lateinit var provider: AndroidSpeechProvider
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val seen = mutableListOf<SpeechState>()

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val service = ComponentName("test.recognizer", "test.recognizer.Service")
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply {
                serviceInfo = ServiceInfo().apply {
                    packageName = service.packageName
                    name = service.className
                }
            },
        )
        provider = AndroidSpeechProvider(context)
        // Collected the way the view models do it.
        scope.launch { provider.speechState.collect { seen += it } }
        provider.startListening()
        idle()
    }

    @After
    fun tearDown() {
        scope.cancel()
        provider.release()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun waitSeconds(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
    private fun latest(): SpeechRecognizer = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
    private fun words(vararg text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(*text))
    }

    private fun partial(text: String) { shadowOf(latest()).triggerOnPartialResults(words(text)); idle() }
    private fun result(vararg text: String) { shadowOf(latest()).triggerOnResults(words(*text)); idle() }
    private fun error(code: Int) { shadowOf(latest()).triggerOnError(code); idle() }
    private fun finish() { provider.finishListening(); idle() }

    private val finals get() = seen.filterIsInstance<SpeechState.Final>()
    private val state get() = provider.speechState.value

    private fun expectedByRecognizer() =
        shadowOf(latest()).lastRecognizerIntent.getStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS)

    @Test
    fun theRecognizerIsToldWhichWordsToExpectFromTheNextPhraseOn() {
        assertEquals(null, expectedByRecognizer())

        provider.expectedWords = listOf("kelmit", "dorvex")
        result("lapte")
        idle()

        assertEquals(arrayListOf("kelmit", "dorvex"), expectedByRecognizer())
    }

    @Test
    fun stop_deliversTheWholePhrase_once_andDoesNotListenAgain() {
        val recognizer = latest()
        partial("lapte")

        finish()
        assertEquals(SpeechState.Finishing("lapte"), state)
        result("lapte zuzu 5", "lapte zuzu cinci")
        waitSeconds(30)

        assertEquals(listOf(SpeechState.Final("lapte zuzu 5", listOf("lapte zuzu cinci"))), finals)
        assertEquals(SpeechState.Idle, state)
        assertSame(recognizer, latest())
        assertTrue(shadowOf(recognizer).isDestroyed)
    }

    @Test
    fun stop_usesTheWordsHeard_whenTheRecognizerFails() {
        partial("lapte zuzu")
        finish()

        error(SpeechRecognizer.ERROR_NETWORK)

        assertEquals(listOf(SpeechState.Final("lapte zuzu")), finals)
        assertEquals(SpeechState.Idle, state)
    }

    @Test
    fun stop_usesTheWordsHeard_whenTheRecognizerNeverAnswers() {
        partial("lapte")
        finish()
        partial("lapte zuzu")
        assertEquals(emptyList<SpeechState>(), finals)

        waitSeconds(5)

        assertEquals(listOf(SpeechState.Final("lapte zuzu")), finals)
        assertEquals(SpeechState.Idle, state)
    }

    @Test
    fun stop_beforeAnythingIsSaid_justStops() {
        finish()
        error(SpeechRecognizer.ERROR_NO_MATCH)

        assertEquals(emptyList<SpeechState>(), finals)
        assertEquals(SpeechState.Idle, state)
    }

    @Test
    fun stop_withoutAnythingHeard_saysWhenTheConnectionFailed() {
        finish()
        error(SpeechRecognizer.ERROR_NETWORK)

        assertTrue("was $state", state is SpeechState.Error)
    }

    @Test
    fun stop_whileWaitingToRetry_stopsAtOnce() {
        error(SpeechRecognizer.ERROR_NETWORK)
        val recognizer = latest()

        finish()
        assertEquals(SpeechState.Idle, state)
        waitSeconds(30)
        assertSame(recognizer, latest())
    }

    @Test
    fun leavingTheScreen_afterStop_dropsThePhrase() {
        partial("lapte")
        finish()
        provider.stopListening()
        waitSeconds(30)

        assertEquals(emptyList<SpeechState>(), finals)
        assertEquals(SpeechState.Idle, state)
    }

    @Test
    fun startingAgain_afterStop_listensToANewPhrase() {
        partial("lapte")
        finish()
        result("lapte")
        provider.startListening()
        idle()
        assertEquals(SpeechState.Listening, state)

        result("pâine")
        assertEquals(listOf("lapte", "pâine"), finals.map { it.text })
        assertEquals("the loop goes on", SpeechState.Listening, state)
    }

    @Test
    fun errorMidPhrase_keepsWhatWasHeard_andGoesOn() {
        val recognizer = latest()
        partial("lapte zuzu 5")

        error(SpeechRecognizer.ERROR_NETWORK)
        waitSeconds(10)

        assertEquals(listOf(SpeechState.Final("lapte zuzu 5")), finals)
        assertEquals(SpeechState.Listening, state)
        assertNotSame(recognizer, latest())
    }

    @Test
    fun stop_worksWhileWaitingToRetry_afterAnErrorMidPhrase() {
        val recognizer = latest()
        partial("lapte")
        error(SpeechRecognizer.ERROR_NETWORK)
        assertEquals(listOf(SpeechState.Final("lapte")), finals)
        assertEquals("Final would disable the button", SpeechState.Listening, state)

        finish()
        waitSeconds(10)

        assertEquals(SpeechState.Idle, state)
        assertSame(recognizer, latest())
    }

    @Test
    fun fatalErrorMidPhrase_keepsWhatWasHeard_andSaysWhatWentWrong() {
        partial("lapte")

        error(SpeechRecognizer.ERROR_AUDIO)

        assertEquals(listOf(SpeechState.Final("lapte")), finals)
        assertEquals(SpeechState.Error("Microfonul nu a putut înregistra."), state)
    }

    @Test
    fun anOldPhrase_isNotDeliveredAgain() {
        partial("lapte")
        result("lapte")
        error(SpeechRecognizer.ERROR_NO_MATCH)
        waitSeconds(1)

        assertEquals(listOf(SpeechState.Final("lapte")), finals)
    }
}
