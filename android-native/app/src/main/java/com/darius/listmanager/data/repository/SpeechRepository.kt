package com.darius.listmanager.data.repository

import com.darius.listmanager.data.speech.SpeechState
import kotlinx.coroutines.flow.Flow

interface SpeechRepository {
    val speechState: Flow<SpeechState>
    /** On when one phrase is expected: silence ends listening. Off: it goes on until stopped. */
    var stopsAfterSilence: Boolean
    fun startListening()
    /** Closes the microphone and drops the phrase being said. */
    fun stopListening()
    /** Stops listening, but still delivers what was said until now. */
    fun finishListening()
    fun release()
}