package org.llmasr.minimal.tts

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier

/** Public platform-managed TTS client, not a package identity or network-behavior guarantee. */
class AndroidSpeechClient(private val app: Context) : SystemReadAloud.Client {
    private var tts: TextToSpeech? = null
    private val revoked = AtomicBoolean()
    private var audio: AudioManager? = null
    private var focus: AudioFocusRequest? = null
    private val focusLost = AtomicBoolean()
    private var selected: Voice? = null
    private var submitted = false
    private var consumed = false
    private var initialized = false
    private var submission = SystemReadAloud.Submission(BooleanSupplier { true })
    override fun bindRequest(submission: SystemReadAloud.Submission) { this.submission = submission }
    override fun initialize(ready: (Boolean) -> Unit) {
        if (revoked.get() || tts != null) { ready(false); return }
        // Android selects the engine, including platform fallback. This does not send text.
        tts = TextToSpeech(app) { status ->
            initialized = status == TextToSpeech.SUCCESS && !revoked.get()
            ready(initialized)
        }
    }
    override fun configure(rate: Float, pitch: Float): Boolean {
        selected = null
        val client = tts ?: return false
        if (!initialized || consumed || revoked.get() || !unlocked() || !SystemReadAloud.validParameter(rate) || !SystemReadAloud.validParameter(pitch)) return false
        val voices = client.voices ?: return false
        val preferred = client.defaultVoice
        val local = voices.filter(::localVoice)
        val voice = local.filter { it.locale.language == "zh" }.minByOrNull { it.name }
            ?: local.firstOrNull { it == preferred }
            ?: local.minByOrNull { it.name }
            ?: return false
        if (client.setVoice(voice) != TextToSpeech.SUCCESS || client.voice != voice) return false
        if (client.setSpeechRate(rate) != TextToSpeech.SUCCESS) return false
        if (client.setPitch(pitch) != TextToSpeech.SUCCESS) return false
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build()
        if (client.setAudioAttributes(attributes) != TextToSpeech.SUCCESS) return false
        val manager = app.getSystemService(AudioManager::class.java) ?: return false
        val gate = submission
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setAcceptsDelayedFocusGain(false).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ value ->
                if (value != AudioManager.AUDIOFOCUS_GAIN) {
                    focusLost.set(true)
                    gate.cancel() // No SDK call, no lock held by speak, wakes the sole worker.
                }
            }, Handler(Looper.getMainLooper())).build()
        audio = manager; focus = request
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        selected = voice
        return !focusLost.get() && !revoked.get() && unlocked()
    }
    override fun voiceDescription(): String {
        val voice = selected ?: return "本地声线不可用"
        val name = voice.name.filter { !it.isISOControl() }.take(80)
        return "系统标记本地声线：$name · ${voice.locale.toLanguageTag()}"
    }
    override fun speak(text: String, id: String, complete: (String, Boolean) -> Unit): Boolean = submit(text, id, submission, complete)
    override fun submit(text: String, id: String, submission: SystemReadAloud.Submission, complete: (String, Boolean) -> Unit): Boolean {
        val client = tts ?: return false
        val voice = selected ?: return false
        if (this.submission !== submission || !initialized || consumed || revoked.get() || focusLost.get() ||
            !unlocked() || !localVoice(voice) || client.voice != voice || client.voices?.contains(voice) != true) return false
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) { if (!revoked.get() && utteranceId != null) complete(utteranceId, true) }
            @Deprecated("SDK abstract compatibility")
            override fun onError(utteranceId: String?) { failed(utteranceId) }
            override fun onError(utteranceId: String?, errorCode: Int) { failed(utteranceId) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { failed(utteranceId) }
            private fun failed(utteranceId: String?) {
                if (!revoked.get() && utteranceId == id) { complete(id, false) }
            }
        }
        if (client.setOnUtteranceProgressListener(listener) != TextToSpeech.SUCCESS) return false
        // All potentially reentrant SDK/environment reads precede the atomic send admission.
        if (!unlocked() || revoked.get() || focusLost.get() || !submission.admit()) return false
        consumed = true; submitted = true
        // One attempt only. SDK reconnect/error is never retried/replayed by the App.
        return client.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS
    }
    override fun stop(): Boolean {
        revoked.set(true); submission.cancel()
        val client = tts ?: return true
        return client.stop() == TextToSpeech.SUCCESS || !submitted
    }
    override fun shutdown() {
        revoked.set(true); submission.cancel(); initialized = false
        try { tts?.shutdown() }
        finally {
            tts = null; selected = null
            val request = focus; focus = null
            if (request != null) audio?.abandonAudioFocusRequest(request)
            audio = null
        }
    }
    private fun unlocked(): Boolean {
        val key = app.getSystemService(KeyguardManager::class.java)
        val power = app.getSystemService(PowerManager::class.java)
        return key != null && !key.isKeyguardLocked && power != null && power.isInteractive
    }
    @Suppress("DEPRECATION")
    private fun localVoice(voice: Voice): Boolean = voice.name.isNotBlank() && voice.locale.language.isNotBlank() &&
        !voice.isNetworkConnectionRequired && voice.features != null &&
        voice.features.none { it != TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS }
}
