package com.darius.listmanager.data.speech

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.StateFlow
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

/** Drives the real provider against Robolectric's recognizer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidSpeechProviderRetryTest {

    private lateinit var provider: AndroidSpeechProvider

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
        provider.startListening()
        idle()
    }

    @After
    fun tearDown() = provider.release()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Long enough for the longest backoff to run. */
    private fun waitForRetry() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))

    private fun latest(): SpeechRecognizer = ShadowSpeechRecognizer.getLatestSpeechRecognizer()

    private fun fail(error: Int) {
        shadowOf(latest()).triggerOnError(error)
        idle()
    }

    private fun failAndRetry(times: Int) = repeat(times) {
        fail(SpeechRecognizer.ERROR_NETWORK)
        waitForRetry()
    }

    @Test
    fun repeatedFailures_stopWithAnErrorAtTheLimit() {
        failAndRetry(ListeningLoopPolicy.MAX_RETRIES)
        assertEquals(SpeechState.Listening, provider.speechState.valueNow())
        val last = latest()

        failAndRetry(1)

        val state = provider.speechState.valueNow()
        assertTrue("expected an error, was $state", state is SpeechState.Error)
        assertTrue((state as SpeechState.Error).message.startsWith("Recunoașterea vocală nu răspunde"))
        assertSame("no recognizer is started after giving up", last, latest())
    }

    @Test
    fun retries_waitLongerEachTime() {
        fail(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        waitForRetry()
        val second = latest()
        fail(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertSame(second, latest())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertNotSame(second, latest())
    }

    @Test
    fun failuresAfterReadyForSpeech_stillReachTheLimit() {
        repeat(ListeningLoopPolicy.MAX_RETRIES + 1) {
            shadowOf(latest()).triggerOnReadyForSpeech(Bundle())
            idle()
            failAndRetry(1)
        }

        assertTrue(provider.speechState.valueNow() is SpeechState.Error)
    }

    @Test
    fun silence_resetsTheCount() {
        failAndRetry(ListeningLoopPolicy.MAX_RETRIES)
        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)

        failAndRetry(ListeningLoopPolicy.MAX_RETRIES)

        assertEquals(SpeechState.Listening, provider.speechState.valueNow())
    }

    @Test
    fun result_resetsTheCount() {
        failAndRetry(ListeningLoopPolicy.MAX_RETRIES)
        shadowOf(latest()).triggerOnResults(
            Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("lapte")) }
        )
        idle()

        failAndRetry(ListeningLoopPolicy.MAX_RETRIES)

        assertEquals(SpeechState.Listening, provider.speechState.valueNow())
    }

    @Test
    fun newStart_resetsTheCount() {
        failAndRetry(ListeningLoopPolicy.MAX_RETRIES + 1)
        provider.startListening()
        idle()

        failAndRetry(ListeningLoopPolicy.MAX_RETRIES)

        assertEquals(SpeechState.Listening, provider.speechState.valueNow())
    }

    @Test
    fun silence_keepsDictationGoingWithoutALimit() {
        repeat(ListeningLoopPolicy.MAX_RETRIES * 3) {
            val before = latest()
            fail(if (it % 2 == 0) SpeechRecognizer.ERROR_NO_MATCH else SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            assertNotSame(before, latest())
        }

        assertEquals(SpeechState.Listening, provider.speechState.valueNow())
    }

    @Test
    fun silence_endsListening_whenOnePhraseIsExpected() {
        provider.stopsAfterSilence = true
        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        assertEquals("one silence still leaves time to look", SpeechState.Listening, provider.speechState.valueNow())
        val last = latest()

        fail(SpeechRecognizer.ERROR_NO_MATCH)
        waitForRetry()

        assertEquals(
            SpeechState.Error("Nu am auzit nimic. Apasă microfonul și încearcă din nou."),
            provider.speechState.valueNow(),
        )
        assertSame(last, latest())
    }

    @Test
    fun emptyResults_countAsSilence() {
        provider.stopsAfterSilence = true
        repeat(ListeningLoopPolicy.MAX_SILENCES) {
            shadowOf(latest()).triggerOnResults(Bundle())
            idle()
        }

        assertTrue(provider.speechState.valueNow() is SpeechState.Error)
    }

    @Test
    fun aBusyRecognizer_betweenSilences_doesNotKeepListeningForever() {
        provider.stopsAfterSilence = true
        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        fail(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        waitForRetry()
        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)

        assertTrue(provider.speechState.valueNow() is SpeechState.Error)
    }

    @Test
    fun onlySilencesInARow_endListening() {
        provider.stopsAfterSilence = true
        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        shadowOf(latest()).triggerOnResults(
            Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("lapte")) }
        )
        idle()
        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        assertEquals(SpeechState.Listening, provider.speechState.valueNow())

        provider.startListening()
        idle()
        fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        assertEquals("a new start counts from zero", SpeechState.Listening, provider.speechState.valueNow())
    }

    private fun StateFlow<SpeechState>.valueNow() = value
}
