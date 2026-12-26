package com.darius.listmanager.data.speech

/** A recognizer lifecycle event the continuous loop reacts to. */
enum class RecognizerEvent {
    RESULTS,          // onResults fired (one utterance finished)
    NO_MATCH,         // ERROR_NO_MATCH
    SPEECH_TIMEOUT,   // ERROR_SPEECH_TIMEOUT (silence)
    RECOGNIZER_BUSY,  // ERROR_RECOGNIZER_BUSY
    TRANSIENT_ERROR,  // network / server / server-disconnected (code 11) / too-many-requests
    FATAL_ERROR       // permissions / audio / client
}

/** What the provider should do next. */
enum class LoopAction {
    RESTART,     // begin a new recognition immediately
    RETRY_SOON,  // begin a new recognition after a short delay
    STOP         // stop the loop and go Idle/Error
}

/**
 * Pure decision logic for the continuous ("one big listening") restart loop.
 * Extracted from [AndroidSpeechProvider] so it can be unit-tested without the
 * Android framework.
 */
object ListeningLoopPolicy {
    /** Retries in a row allowed before the loop gives up. */
    const val MAX_RETRIES = 5
    private const val FIRST_RETRY_DELAY_MILLIS = 300L

    /**
     * Silences in a row that end listening when one phrase is expected. The recognizer reports
     * one after a few seconds, so the second still leaves time to look at the shelf.
     */
    const val MAX_SILENCES = 2

    fun isSilence(event: RecognizerEvent): Boolean =
        event == RecognizerEvent.NO_MATCH || event == RecognizerEvent.SPEECH_TIMEOUT

    /**
     * Wait before retry number [attempt] (1-based), doubling each time, or null
     * once the limit is passed. The caller restarts the count after a result or
     * silence, but not at ready-for-speech, which also comes before a network error.
     */
    fun retryDelayMillis(attempt: Int): Long? =
        if (attempt > MAX_RETRIES) null else FIRST_RETRY_DELAY_MILLIS shl (attempt - 1)

    fun decide(event: RecognizerEvent, wantListening: Boolean): LoopAction {
        if (!wantListening) return LoopAction.STOP
        return when (event) {
            RecognizerEvent.RESULTS -> LoopAction.RESTART
            RecognizerEvent.NO_MATCH -> LoopAction.RESTART
            RecognizerEvent.SPEECH_TIMEOUT -> LoopAction.RESTART
            RecognizerEvent.RECOGNIZER_BUSY -> LoopAction.RETRY_SOON
            RecognizerEvent.TRANSIENT_ERROR -> LoopAction.RETRY_SOON
            RecognizerEvent.FATAL_ERROR -> LoopAction.STOP
        }
    }
}

/**
 * Gives every explicit start its own generation. Callbacks and delayed retries
 * from an older recognizer cannot affect a stopped or newly started session.
 */
internal class RecognitionSessionGate {
    private var generation = 0L
    private var active = false

    @Synchronized
    fun start(): Long {
        generation += 1
        active = true
        return generation
    }

    @Synchronized
    fun stop() {
        active = false
        generation += 1
    }

    @Synchronized
    fun isCurrent(candidate: Long): Boolean = active && candidate == generation

    @Synchronized
    fun stopIfCurrent(candidate: Long): Boolean {
        if (!active || candidate != generation) return false
        active = false
        generation += 1
        return true
    }
}
