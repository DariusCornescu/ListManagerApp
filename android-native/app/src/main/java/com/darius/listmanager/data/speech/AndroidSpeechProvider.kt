package com.darius.listmanager.data.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.darius.listmanager.data.repository.SpeechRepository
import com.darius.listmanager.util.SensitiveLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TIMING_TAG = "DictationTiming"

/** How long Stop waits for the recognizer's own text before using what was heard so far. */
private const val FINISH_TIMEOUT_MILLIS = 4_000L

class AndroidSpeechProvider(private val context: Context) : SpeechRepository {

    private val _speechState = MutableStateFlow<SpeechState>(SpeechState.Idle)
    override val speechState: StateFlow<SpeechState> = _speechState.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionGate = RecognitionSessionGate()
    @Volatile
    private var endOfSpeechAt: Long? = null
    override var stopsAfterSilence = false
    override var expectedWords: List<String> = emptyList()

    private var retryCount = 0
    private var silences = 0
    private var generation = 0L
    /** The latest partial text of the phrase being said. */
    private var heard = ""
    /** True from the start of a phrase until its result or error. */
    private var recognizing = false
    private var finishing = false

    private val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ro-RO") // Romanian
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        // Ask for several hypotheses so the matcher can rank the catalog against
        // all of them (N-best), not just the recognizer's top guess.
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
    }

    override fun startListening() {
        Log.d("Speech", "Starting continuous listening...")

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            sessionGate.stop()
            _speechState.value = SpeechState.Error("Recunoașterea vocală nu este disponibilă pe acest telefon.")
            return
        }

        mainHandler.removeCallbacksAndMessages(null)
        generation = sessionGate.start()
        retryCount = 0
        silences = 0
        beginRecognition(generation)
    }

    override fun stopListening() {
        Log.d("Speech", "Stopping continuous listening")
        sessionGate.stop()
        mainHandler.removeCallbacksAndMessages(null)
        closeRecognizer()
        _speechState.value = SpeechState.Idle
    }

    override fun finishListening() {
        if (finishing) return
        if (!recognizing) {
            // Between two phrases there is nothing to wait for.
            stopListening()
            return
        }
        Log.d("Speech", "Finishing the current phrase")
        val session = generation
        finishing = true
        _speechState.value = SpeechState.Finishing(heard)
        mainHandler.postDelayed({ endPhrase(session, takeHeard()) }, FINISH_TIMEOUT_MILLIS)
        try {
            speechRecognizer?.stopListening()
        } catch (e: Exception) {
            Log.e("Speech", "Error finishing the phrase", e)
            endPhrase(session, takeHeard())
        }
    }

    private fun closeRecognizer() {
        recognizing = false
        finishing = false
        heard = ""
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (e: Exception) {
            Log.e("Speech", "Error closing the recognizer", e)
        }
        speechRecognizer = null
    }

    private fun takeHeard(): String = heard.also { heard = "" }

    /** After Stop: deliver [text], then close, with [errorMessage] if nothing could be kept. */
    private fun endPhrase(generation: Long, text: String, errorMessage: String? = null) {
        if (!sessionGate.isCurrent(generation)) return
        if (text.isNotBlank()) _speechState.value = SpeechState.Final(text)
        closeAfterStop(generation, errorMessage.takeIf { text.isBlank() })
    }

    /** Ends the session now. The state follows in a post, so a Final set just before is seen first. */
    private fun closeAfterStop(generation: Long, errorMessage: String? = null) {
        if (!sessionGate.stopIfCurrent(generation)) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            closeRecognizer()
            _speechState.value = errorMessage?.let { SpeechState.Error(it) } ?: SpeechState.Idle
        }
    }

    /** (Re)create the recognizer for one utterance in the same explicit session. */
    private fun beginRecognition(generation: Long) {
        if (!sessionGate.isCurrent(generation)) return
        closeRecognizer()
        initializeSpeechRecognizer(generation)
        try {
            if (!sessionGate.isCurrent(generation)) return
            speechRecognizer?.startListening(intentWithExpectedWords())
            recognizing = true
            _speechState.value = SpeechState.Listening
        } catch (e: Exception) {
            Log.e("Speech", "Failed to start listening", e)
            if (sessionGate.stopIfCurrent(generation)) {
                _speechState.value = SpeechState.Error("Recunoașterea vocală nu a pornit. Încearcă din nou.")
            }
        }
    }

    /** Read anew for each phrase, since the catalog can change while listening. */
    private fun intentWithExpectedWords(): Intent {
        val words = expectedWords
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && words.isNotEmpty()) {
            Intent(recognizerIntent)
                .putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(words))
        } else {
            recognizerIntent
        }
    }

    /** Apply the loop policy for [event]; restart, retry after a delay, or stop. */
    private fun applyPolicy(
        generation: Long,
        event: RecognizerEvent,
        errorMessage: String? = null,
    ) {
        if (!sessionGate.isCurrent(generation)) return
        // A busy recognizer says nothing about whether someone is speaking, so it leaves the count.
        if (ListeningLoopPolicy.isSilence(event)) silences++
        if (stopsAfterSilence && silences >= ListeningLoopPolicy.MAX_SILENCES) {
            closeAfterStop(generation, "Nu am auzit nimic. Apasă microfonul și încearcă din nou.")
            return
        }
        when (ListeningLoopPolicy.decide(event, wantListening = true)) {
            LoopAction.RESTART -> {
                // A result or silence shows that the recognizer works.
                retryCount = 0
                mainHandler.post {
                    if (sessionGate.isCurrent(generation)) beginRecognition(generation)
                }
            }
            LoopAction.RETRY_SOON -> {
                val delayMillis = ListeningLoopPolicy.retryDelayMillis(++retryCount)
                if (delayMillis == null) {
                    sessionGate.stopIfCurrent(generation)
                    _speechState.value = SpeechState.Error(
                        "Recunoașterea vocală nu răspunde. Verifică internetul și apasă din nou microfonul."
                    )
                } else {
                    // Words kept from a failed phrase leave the state at Final, which disables Stop.
                    if (_speechState.value is SpeechState.Final) _speechState.value = SpeechState.Listening
                    mainHandler.postDelayed({
                        if (sessionGate.isCurrent(generation)) beginRecognition(generation)
                    }, delayMillis)
                }
            }
            LoopAction.STOP -> {
                if (errorMessage != null && sessionGate.isCurrent(generation)) {
                    // Fatal error while the user still wanted to listen: surface it.
                    _speechState.value = SpeechState.Error(errorMessage)
                } else {
                    _speechState.value = SpeechState.Idle
                }
                sessionGate.stopIfCurrent(generation)
            }
        }
    }

    private fun initializeSpeechRecognizer(generation: Long) {
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    endOfSpeechAt = SystemClock.elapsedRealtime()
                    Log.d(TIMING_TAG, "End of speech")
                }

                override fun onError(error: Int) {
                    val event = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> RecognizerEvent.NO_MATCH
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> RecognizerEvent.SPEECH_TIMEOUT
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> RecognizerEvent.RECOGNIZER_BUSY
                        // Transient network/server hiccups (incl. code 11
                        // SERVER_DISCONNECTED) — keep the continuous loop alive
                        // instead of killing the whole session.
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                        SpeechRecognizer.ERROR_SERVER,
                        SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> RecognizerEvent.TRANSIENT_ERROR
                        else -> RecognizerEvent.FATAL_ERROR
                    }
                    val message = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "Microfonul nu a putut înregistra."
                        SpeechRecognizer.ERROR_CLIENT -> "Recunoașterea vocală s-a oprit. Încearcă din nou."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Am nevoie de acces la microfon."
                        SpeechRecognizer.ERROR_NETWORK -> "Nu există conexiune la internet."
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Conexiunea la internet e prea lentă."
                        SpeechRecognizer.ERROR_SERVER -> "Serviciul de recunoaștere nu răspunde."
                        else -> "Recunoașterea vocală a eșuat (cod $error)."
                    }
                    Log.d("Speech", "onError code=$error -> $event")
                    if (!sessionGate.isCurrent(generation)) return
                    recognizing = false
                    val unfinished = takeHeard()
                    if (unfinished.isNotBlank()) silences = 0
                    when {
                        // Silence after Stop only means that nothing more was said.
                        finishing -> endPhrase(
                            generation, unfinished,
                            errorMessage = message.takeIf { event == RecognizerEvent.TRANSIENT_ERROR },
                        )
                        // The recognizer gave up mid-phrase. What it had heard is better than nothing.
                        unfinished.isNotBlank() -> {
                            _speechState.value = SpeechState.Final(unfinished)
                            mainHandler.post { applyPolicy(generation, event, errorMessage = message) }
                        }
                        else -> applyPolicy(generation, event, errorMessage = message)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!sessionGate.isCurrent(generation)) return
                    recognizing = false
                    val unfinished = takeHeard()
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.takeIf { it.isNotBlank() } ?: unfinished
                    val hypothesisCount = matches?.size ?: 0
                    // How long the recognizer took to hand over the text once speech ended.
                    val sinceEnd = endOfSpeechAt?.let { SystemClock.elapsedRealtime() - it }
                    Log.d(TIMING_TAG, "Recognizer result ${sinceEnd?.let { "$it ms after end of speech" } ?: "without an end of speech"}")
                    endOfSpeechAt = null
                    SensitiveLog.d("Speech", "Final result received ($hypothesisCount hypotheses)") {
                        "Final result: '$text' ($hypothesisCount hypotheses)"
                    }
                    if (text.isNotBlank()) {
                        val alternatives = matches?.drop(1)?.filter { it.isNotBlank() } ?: emptyList()
                        silences = 0
                        _speechState.value = SpeechState.Final(text, alternatives)
                    }
                    // Some recognizers answer silence with an empty result.
                    val event = if (text.isBlank()) RecognizerEvent.NO_MATCH else RecognizerEvent.RESULTS
                    if (finishing) closeAfterStop(generation) else applyPolicy(generation, event)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!sessionGate.isCurrent(generation)) return
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull() ?: ""
                    if (text.isNotBlank()) {
                        heard = text
                        _speechState.value =
                            if (finishing) SpeechState.Finishing(text) else SpeechState.Partial(text)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    override fun release() {
        Log.d("Speech", "Releasing speech recognizer")
        sessionGate.stop()
        mainHandler.removeCallbacksAndMessages(null)
        closeRecognizer()
    }
}
