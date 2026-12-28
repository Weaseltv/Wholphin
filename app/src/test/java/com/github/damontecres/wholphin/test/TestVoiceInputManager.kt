package com.github.damontecres.wholphin.test

import android.app.Application
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.ui.components.VoiceInputManager
import com.github.damontecres.wholphin.ui.components.VoiceInputState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class TestVoiceInputManager {
    private val app = RuntimeEnvironment.getApplication()
    private val audio = shadowOf(app.getSystemService(AudioManager::class.java))
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)!!
    private val main = shadowOf(Looper.getMainLooper())
    private val manager = VoiceInputManager(app)

    @Before
    fun online() {
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
    }

    @After
    fun close() {
        manager.close()
        main.idle()
    }

    private fun start(): ShadowSpeechRecognizer {
        manager.startListening()
        main.idle()
        assertEquals(VoiceInputState.Starting, manager.state.value)
        return shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    private fun results(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    @Test
    fun `grant starts one recognizer even if the button is pressed again`() {
        assertEquals(VoiceInputState.Idle, manager.state.value)
        assertEquals(0f, manager.soundLevel.value)
        assertEquals("", manager.partialResult.value)

        manager.onPermissionGranted()
        main.idle()
        assertEquals(VoiceInputState.Starting, manager.state.value)
        val first = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertTrue(shadowOf(first).lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        manager.startListening()
        main.idle()
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        shadowOf(first).triggerOnReadyForSpeech(null)
        main.idle()
        assertEquals(VoiceInputState.Listening, manager.state.value)
        manager.startListening()
        main.idle()
        assertSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        assertFalse(shadowOf(first).isDestroyed)
    }

    @Test
    fun `permission denial can be acknowledged without starting recognition`() {
        manager.onPermissionDenied()
        main.idle()
        assertEquals(VoiceInputState.Error(R.string.voice_error_permissions, false), manager.state.value)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        manager.acknowledge()
        main.idle()
        assertEquals(VoiceInputState.Idle, manager.state.value)
    }

    @Test
    fun `results replace the partial text and silence the meter until acknowledged`() {
        val recognizer = start()
        recognizer.triggerOnPartialResults(results("hel"))
        recognizer.triggerOnPartialResults(results(" "))
        recognizer.triggerOnRmsChanged(4f)
        main.idle()
        assertEquals("hel", manager.partialResult.value)
        assertEquals(0.5f, manager.soundLevel.value, 0.01f)
        recognizer.triggerOnEndOfSpeech()
        main.idle()
        assertEquals(VoiceInputState.Processing, manager.state.value)
        recognizer.triggerOnResults(results("hello world"))
        main.idle()
        assertEquals(VoiceInputState.Result("hello world"), manager.state.value)
        assertEquals(0f, manager.soundLevel.value)
        manager.acknowledge()
        main.idle()
        assertEquals(VoiceInputState.Idle, manager.state.value)
    }

    @Test
    fun `sound level is clamped at both ends`() {
        val recognizer = start()
        recognizer.triggerOnRmsChanged(20f)
        main.idle()
        assertEquals(1f, manager.soundLevel.value)
        recognizer.triggerOnRmsChanged(-10f)
        main.idle()
        assertEquals(0f, manager.soundLevel.value)
    }

    @Test
    fun `a missing or blank result lets the viewer try again`() {
        for (response in listOf(null, results(""), results("  "))) {
            start().triggerOnResults(response)
            main.idle()
            assertEquals(VoiceInputState.Error(R.string.voice_error_no_match, true), manager.state.value)
            manager.stopListening()
            main.idle()
        }
    }

    @Test
    fun `recognition errors explain the failure and whether the viewer can retry`() {
        fun checkError(
            code: Int,
            message: Int,
            retryable: Boolean,
        ) {
            val recognizer = start()
            recognizer.triggerOnRmsChanged(5f)
            recognizer.triggerOnPartialResults(results("unfinished"))
            recognizer.triggerOnError(code)
            main.idle()
            assertEquals("error $code", VoiceInputState.Error(message, retryable), manager.state.value)
            assertEquals(0f, manager.soundLevel.value)
            assertEquals("", manager.partialResult.value)
            assertTrue(recognizer.isDestroyed)
        }

        checkError(SpeechRecognizer.ERROR_NETWORK, R.string.voice_error_network, true)
        checkError(SpeechRecognizer.ERROR_NO_MATCH, R.string.voice_error_no_match, true)
        checkError(SpeechRecognizer.ERROR_SERVER, R.string.voice_error_server, true)
        checkError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, R.string.voice_error_speech_timeout, true)
        checkError(SpeechRecognizer.ERROR_NETWORK_TIMEOUT, R.string.voice_error_network_timeout, true)
        checkError(SpeechRecognizer.ERROR_AUDIO, R.string.voice_error_audio, false)
        checkError(SpeechRecognizer.ERROR_CLIENT, R.string.voice_error_client, false)
        checkError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY, R.string.voice_error_busy, false)
        checkError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, R.string.voice_error_permissions, false)
        checkError(SpeechRecognizer.ERROR_TOO_MANY_REQUESTS, R.string.voice_error_busy, false)
        checkError(999, R.string.voice_error_unknown, false)
    }

    @Test
    fun `stop clears the meter and text and ignores stale callbacks on the next start`() {
        val first = start()
        first.triggerOnReadyForSpeech(null)
        first.triggerOnRmsChanged(4f)
        first.triggerOnPartialResults(results("partial"))
        main.idle()
        manager.stopListening()
        main.idle()
        assertTrue(first.isDestroyed)
        assertSame(audio.lastAudioFocusRequest.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
        assertEquals(VoiceInputState.Idle, manager.state.value)
        assertEquals(0f, manager.soundLevel.value)
        assertEquals("", manager.partialResult.value)

        val second = start()
        assertEquals("", manager.partialResult.value)
        first.triggerOnError(SpeechRecognizer.ERROR_NETWORK)
        first.triggerOnResults(results("late result"))
        main.idle()
        assertEquals(VoiceInputState.Starting, manager.state.value)
        second.triggerOnResults(results("new result"))
        main.idle()
        assertEquals(VoiceInputState.Result("new result"), manager.state.value)
    }

    @Test
    fun `missing connectivity is retryable and never opens the microphone`() {
        val network = connectivity.activeNetwork
        val shadow = shadowOf(connectivity)

        fun expectNetworkError() {
            manager.startListening()
            main.idle()
            assertEquals(VoiceInputState.Error(R.string.voice_error_network, true), manager.state.value)
            assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            manager.acknowledge()
            main.idle()
        }
        shadow.setNetworkCapabilities(network, ShadowNetworkCapabilities.newInstance())
        expectNetworkError()
        shadow.setNetworkCapabilities(network, null)
        expectNetworkError()
        shadow.setActiveNetworkInfo(null)
        expectNetworkError()
    }

    @Test
    fun `denied audio focus is retryable and never opens the microphone`() {
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        manager.startListening()
        main.idle()
        assertEquals(VoiceInputState.Error(R.string.voice_error_audio, true), manager.state.value)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    @Test
    fun `transient focus loss leaves speech active and permanent loss stops it`() {
        val recognizer = start()
        recognizer.triggerOnReadyForSpeech(null)
        main.idle()
        val listener = audio.lastAudioFocusRequest.listener
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        main.idle()
        assertEquals(VoiceInputState.Listening, manager.state.value)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        main.idle()
        assertEquals(VoiceInputState.Idle, manager.state.value)
        assertTrue(recognizer.isDestroyed)
    }

    @Test
    fun `listening timeout returns the partial phrase and closes the microphone`() {
        val recognizer = start()
        recognizer.triggerOnReadyForSpeech(null)
        recognizer.triggerOnPartialResults(results("almost"))
        main.idleFor(Duration.ofMillis(7_999))
        assertEquals(VoiceInputState.Listening, manager.state.value)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(VoiceInputState.Result("almost"), manager.state.value)
        assertTrue(recognizer.isDestroyed)
    }
}
