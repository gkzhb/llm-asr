package org.llmasr.minimal.tts

import android.content.Intent
import android.media.AudioFormat
import android.os.IBinder
import android.os.Process
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import java.util.Locale
import java.util.function.BooleanSupplier

/** Standard inherited Android engine Binder, including framework playback and caller-supplied file FD.
 * This implementation adds only fixed-voice synthesis; no own player/history/file persistence. */
class MeloTextToSpeechService : TextToSpeechService() {
    private val runtime by lazy { MeloRuntime.get(applicationContext) }
    private val requests by lazy { MeloProviderRequest(runtime.tasks, runtime::generateProvider) }
    @Volatile private var destroyed = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId) // Binding only: no started/sticky service entry.
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? =
        if (!destroyed && intent?.action == TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE) super.onBind(intent) else null

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val supported = localeStatus(lang, country, variant)
        return if (supported >= TextToSpeech.LANG_AVAILABLE && !runtime.present()) TextToSpeech.LANG_MISSING_DATA else supported
    }
    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int = onIsLanguageAvailable(lang, country, variant)
    override fun onGetLanguage(): Array<String> = arrayOf("zho", "CHN", "")
    override fun onGetVoices(): List<Voice> = if (!runtime.present()) emptyList() else listOf(
        Voice(VOICE, Locale.SIMPLIFIED_CHINESE, Voice.QUALITY_NORMAL, Voice.LATENCY_VERY_HIGH, false, emptySet()))
    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? =
        if (onIsLanguageAvailable(lang, country, variant) >= TextToSpeech.LANG_AVAILABLE) VOICE else null
    override fun onIsValidVoiceName(voiceName: String?): Int =
        if (voiceName == VOICE && runtime.present()) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    override fun onLoadVoice(voiceName: String?): Int = onIsValidVoiceName(voiceName)
    override fun onGetFeaturesForLanguage(lang: String?, country: String?, variant: String?): Set<String> = emptySet()
    override fun onStop() {
        // No request identity: an old framework stop may arrive during a newer
        // request. Only the exact callback's failed operations or onDestroy
        // revoke generation ownership; never sticky-cancel/poison the next one.
    }
    override fun onDestroy() {
        destroyed = true
        requests.destroy() // Revoke only. Shared/native ownership ends on actual worker completion.
        super.onDestroy()
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (callback == null) return
        var terminal = false
        var started = false
        var frameworkRefused = false
        fun frameworkCall(call: () -> Int): Boolean {
            val result = try { call() } catch (failure: Exception) {
                frameworkRefused = true
                throw failure
            }
            if (result != TextToSpeech.SUCCESS) frameworkRefused = true
            return result == TextToSpeech.SUCCESS
        }
        fun finish(success: Boolean, code: Int = TextToSpeech.ERROR_SYNTHESIS) {
            if (terminal || frameworkRefused) return
            terminal = true // Never replay a terminal operation, including exceptions.
            if (callback.hasFinished()) return
            if (success) {
                callback.done() // Own worker has released; a non-success is not retried.
            } else {
                // error() is void and cannot atomically exclude a concurrent framework
                // stop. Report genuine failures, but do not promise global one-terminal
                // ordering in that opaque race. Observed framework refusal never gets here.
                callback.error(code)
                // Started File callbacks leave mDone=false on error. Android's
                // hasStarted&&!hasFinished fallback supplies exactly one done; ours
                // would cause a second error dispatch. Pre-start failures need our done.
                if (!started && !callback.hasStarted() && !callback.hasFinished()) callback.done()
            }
        }
        try {
            if (destroyed || request == null || request.callerUid == Process.myUid()) {
                // Our App system client already owns the same worker: fail closed, no recursion.
                finish(false, TextToSpeech.ERROR_SERVICE); return
            }
            val bytes = MeloReadAloud.encode(request.charSequenceText?.toString(), 1024, 3072)
            if (bytes == null || request.speechRate <= 0 || request.pitch <= 0 ||
                localeStatus(request.language, request.country, request.variant) < TextToSpeech.LANG_AVAILABLE ||
                (!request.voiceName.isNullOrEmpty() && request.voiceName != VOICE)) {
                finish(false, TextToSpeech.ERROR_INVALID_REQUEST); return
            }
            // Positive Android slider values are accepted but intentionally ignored: fixed voice.
            requests.run(bytes, { pcm, cancelled -> deliver(callback, pcm, cancelled) { call -> frameworkCall(call) } }, { success -> finish(success) }, {
                if (callback.maxBufferSize < 2) false else {
                    started = frameworkCall { callback.start(44100, AudioFormat.ENCODING_PCM_16BIT, 1) }
                    started
                }
            })
        } catch (_: Exception) {
            try { finish(false) } catch (_: RuntimeException) { /* Callback transport failed, never retry. */ }
        } catch (_: LinkageError) {
            try { finish(false) } catch (_: RuntimeException) { /* No callback replay. */ }
        }
    }

    private fun deliver(callback: SynthesisCallback, pcm: ShortArray, cancelled: BooleanSupplier,
        accepted: (() -> Int) -> Boolean): Boolean {
        val size = minOf(8192, callback.maxBufferSize) / 2 * 2
        if (size < 2 || pcm.isEmpty() || pcm.size > 44100 * 120 || cancelled.asBoolean) return false
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < pcm.size) {
            if (cancelled.asBoolean) return false
            val count = minOf(bytes.size / 2, pcm.size - offset)
            for (i in 0 until count) {
                val sample = pcm[offset + i].toInt()
                bytes[2 * i] = sample.toByte()
                bytes[2 * i + 1] = (sample shr 8).toByte()
            }
            if (!accepted { callback.audioAvailable(bytes, 0, count * 2) }) return false
            offset += count
        }
        return !cancelled.asBoolean
    }

    companion object {
        const val VOICE = "llmasr-melo-zh-CN-v1"
        internal fun localeStatus(lang: String?, country: String?, variant: String?): Int = when {
            lang != "zho" && lang != "chi" -> TextToSpeech.LANG_NOT_SUPPORTED
            !variant.isNullOrEmpty() -> TextToSpeech.LANG_NOT_SUPPORTED
            country.isNullOrEmpty() -> TextToSpeech.LANG_AVAILABLE
            country == "CHN" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            else -> TextToSpeech.LANG_NOT_SUPPORTED
        }
    }
}
