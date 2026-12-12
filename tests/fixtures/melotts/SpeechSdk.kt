@file:Suppress("UNUSED_PARAMETER")
package android.speech.tts

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioAttributes
import java.util.Locale

class Voice(val name: String, val locale: Locale = Locale.SIMPLIFIED_CHINESE,
    val isNetworkConnectionRequired: Boolean = false, val features: Set<String> = emptySet())
abstract class UtteranceProgressListener {
    abstract fun onStart(utteranceId: String?)
    abstract fun onDone(utteranceId: String?)
    abstract fun onError(utteranceId: String?)
    open fun onError(utteranceId: String?, errorCode: Int) = onError(utteranceId)
    open fun onStop(utteranceId: String?, interrupted: Boolean) = Unit
}
class TextToSpeech(val context: Context, ready: (Int) -> Unit) {
    constructor(context: Context, ready: (Int) -> Unit, engine: String) : this(context, ready)
    object Engine { const val INTENT_ACTION_TTS_SERVICE = "android.intent.action.TTS_SERVICE"; const val KEY_FEATURE_EMBEDDED_SYNTHESIS = "embeddedTts" }
    @JvmField var voice: Voice? = null
    val voices: Set<Voice>? get() = offered
    val defaultVoice: Voice? get() = preferred
    var rate = 0f
    @JvmField var pitch = 0f
    var stops = 0
    var shutdowns = 0
    var listener: UtteranceProgressListener? = null
    var utterance = ""
    init {
        last = this
        // Public Android35 platform-managed session need not invoke Context.bindService.
        ready(initResult)
    }
    fun setVoice(value: Voice): Int { if (voiceResult == SUCCESS) voice = value; return voiceResult }
    fun setSpeechRate(value: Float): Int { rate = value; rateCalls++; return rateResult }
    fun setPitch(value: Float): Int { pitch = value; pitchCalls++; return pitchResult }
    fun setAudioAttributes(value: AudioAttributes): Int = attributesResult
    fun setOnUtteranceProgressListener(value: UtteranceProgressListener): Int { listener = value; return listenerResult }
    fun speak(text: CharSequence, queue: Int, params: Any?, id: String): Int { speakHook?.invoke(); texts.add(text.toString()); utterance = id; queues.add(queue); return speakResult }
    fun stop(): Int { stopHook?.invoke(); stops++; return SUCCESS }
    fun shutdown() { shutdowns++ }
    companion object {
        const val SUCCESS = 0
        const val ERROR = -1
        const val QUEUE_FLUSH = 0
        var speakHook: (() -> Unit)? = null
        var stopHook: (() -> Unit)? = null
        var last: TextToSpeech? = null
        var offered: Set<Voice>? = emptySet()
        var preferred: Voice? = null
        var texts = mutableListOf<String>()
        var queues = mutableListOf<Int>()
        var initResult = SUCCESS
        var voiceResult = SUCCESS
        var rateResult = SUCCESS
        var pitchResult = SUCCESS
        var attributesResult = SUCCESS
        var listenerResult = SUCCESS
        var speakResult = SUCCESS
        var fallbackAllowed = false
        var rateCalls = 0
        var pitchCalls = 0
        fun reset() {
            speakHook = null; stopHook = null; last = null; offered = emptySet(); preferred = null; texts.clear(); queues.clear()
            initResult = SUCCESS; voiceResult = SUCCESS; rateResult = SUCCESS; pitchResult = SUCCESS
            attributesResult = SUCCESS; listenerResult = SUCCESS; speakResult = SUCCESS
            rateCalls = 0; pitchCalls = 0; fallbackAllowed = false
        }
    }
}
