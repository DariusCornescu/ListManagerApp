package com.darius.listmanager.ui

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.darius.listmanager.data.speech.SpeechState
import com.darius.listmanager.ui.components.KEEP_SCREEN_ON_MILLIS
import com.darius.listmanager.ui.components.KeepScreenOnWhileDictating
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepScreenOnUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var speech by mutableStateOf<SpeechState>(SpeechState.Idle)
    private var shown by mutableStateOf(true)
    private var otherShown by mutableStateOf(false)
    private lateinit var view: View

    private fun start() = rule.setContent {
        view = LocalView.current
        if (shown) KeepScreenOnWhileDictating(speech)
        if (otherShown) KeepScreenOnWhileDictating(SpeechState.Idle)
    }

    private fun assertKeptOn(expected: Boolean) {
        rule.waitForIdle()
        assertEquals("$speech", expected, view.keepScreenOn)
    }

    @Test
    fun screenStaysOn_onlyWhileListening() {
        start()
        assertKeptOn(false)
        for (state in listOf(SpeechState.Listening, SpeechState.Partial("a"), SpeechState.Finishing("a"), SpeechState.Final("a"))) {
            speech = state
            assertKeptOn(true)
        }
        speech = SpeechState.Error("x")
        assertKeptOn(false)

        speech = SpeechState.Listening
        assertKeptOn(true)
        shown = false
        assertKeptOn(false)
    }

    @Test
    fun aScreenThatLeaves_doesNotTurnItOffForTheNextOne() {
        otherShown = true
        start()
        speech = SpeechState.Listening
        assertKeptOn(true)

        otherShown = false
        assertKeptOn(true)
    }

    @Test
    fun aLongSilence_letsThePhoneSleep_untilSomethingIsSaid() {
        start()
        speech = SpeechState.Listening
        assertKeptOn(true)

        rule.mainClock.advanceTimeBy(KEEP_SCREEN_ON_MILLIS + 1_000)
        assertKeptOn(false)

        speech = SpeechState.Partial("lapte")
        assertKeptOn(true)
    }
}
