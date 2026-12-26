package com.darius.listmanager.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import com.darius.listmanager.data.speech.SpeechState
import kotlinx.coroutines.delay

/** Silence after which the phone may sleep again, so one left on a shelf does not stay on. */
internal const val KEEP_SCREEN_ON_MILLIS = 2 * 60 * 1000L

/**
 * Keeps the screen on while someone dictates. The microphone stops with its screen, so without
 * this a phone that went to sleep would cut the dictation short.
 */
@Composable
internal fun KeepScreenOnWhileDictating(speechState: SpeechState) {
    val listening = speechState !is SpeechState.Idle && speechState !is SpeechState.Error
    val heard = when (speechState) {
        is SpeechState.Partial -> speechState.text
        is SpeechState.Finishing -> speechState.text
        is SpeechState.Final -> speechState.text
        else -> null
    }
    var keepOn by remember { mutableStateOf(false) }
    LaunchedEffect(listening, heard) {
        keepOn = listening
        if (listening) {
            delay(KEEP_SCREEN_ON_MILLIS)
            keepOn = false
        }
    }
    val view = LocalView.current
    DisposableEffect(view, keepOn) {
        // Screens share this view, so only the one that turned it on may turn it off.
        val turnedOn = keepOn
        if (turnedOn) view.keepScreenOn = true
        onDispose { if (turnedOn) view.keepScreenOn = false }
    }
}
