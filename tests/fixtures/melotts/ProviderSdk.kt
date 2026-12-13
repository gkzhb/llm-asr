@file:Suppress("UNUSED_PARAMETER")
package android.speech.tts

import android.content.Intent
import android.os.IBinder
import java.util.Locale

class Voice(val name: String, val locale: Locale, val quality: Int, val latency: Int, val isNetworkConnectionRequired: Boolean, val features: Set<String>) {
    companion object { const val QUALITY_NORMAL = 300; const val LATENCY_VERY_HIGH = 500 }
}
open class TextToSpeechService {
    val applicationContext: Any get() = this
    var stoppedStart = -1
    fun stopSelf(startId: Int) { stoppedStart = startId }
    open fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = 0
    open fun onBind(intent: Intent?): IBinder? = IBinder()
    companion object { const val START_NOT_STICKY = 2 }
    open fun onDestroy() {}
    open fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int = -2
    open fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int = -2
    open fun onGetLanguage(): Array<String> = emptyArray()
    open fun onGetVoices(): List<Voice> = emptyList()
    open fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? = null
    open fun onIsValidVoiceName(voiceName: String?): Int = -1
    open fun onLoadVoice(voiceName: String?): Int = -1
    open fun onGetFeaturesForLanguage(lang: String?, country: String?, variant: String?): Set<String> = emptySet()
    open fun onStop() {}
    open fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {}
}
class SynthesisRequest(val charSequenceText: CharSequence? = "固定文字", val speechRate: Int = 100, val pitch: Int = 100,
    val language: String? = "zho", val country: String? = "CHN", val variant: String? = "", val voiceName: String? = "",
    val callerUid: Int = 2000)
interface SynthesisCallback {
    val maxBufferSize: Int
    fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int
    fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int
    fun done(): Int
    fun error(errorCode: Int)
    fun hasStarted(): Boolean = false
    fun hasFinished(): Boolean = false
}
class TextToSpeech {
    object Engine { const val INTENT_ACTION_TTS_SERVICE = "android.intent.action.TTS_SERVICE" }
    companion object {
        const val SUCCESS = 0; const val ERROR = -1
        const val LANG_AVAILABLE = 0; const val LANG_COUNTRY_AVAILABLE = 1; const val LANG_COUNTRY_VAR_AVAILABLE = 2
        const val LANG_MISSING_DATA = -1; const val LANG_NOT_SUPPORTED = -2
        const val ERROR_SYNTHESIS = -3; const val ERROR_SERVICE = -4; const val ERROR_INVALID_REQUEST = -8; const val ERROR_NOT_INSTALLED_YET = -9
    }
}
