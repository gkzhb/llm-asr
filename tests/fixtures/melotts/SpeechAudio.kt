@file:Suppress("UNUSED_PARAMETER")
package android.media

import android.os.Handler
class AudioAttributes { class Builder { fun setUsage(value: Int) = this; fun setContentType(value: Int) = this; fun setAllowedCapturePolicy(value: Int) = this; fun build() = AudioAttributes() }; companion object { const val USAGE_MEDIA = 1; const val CONTENT_TYPE_SPEECH = 1; const val ALLOW_CAPTURE_BY_NONE = 3 } }
class AudioFocusRequest(val listener: (Int) -> Unit) { class Builder(value: Int) { private var listener: (Int) -> Unit = {}; fun setAudioAttributes(value: AudioAttributes) = this; fun setAcceptsDelayedFocusGain(value: Boolean) = this; fun setWillPauseWhenDucked(value: Boolean) = this; fun setOnAudioFocusChangeListener(callback: (Int) -> Unit, handler: Handler) = apply { listener = callback }; fun build() = AudioFocusRequest(listener) } }
class AudioManager { var granted = true; var requests = 0; var abandons = 0; var focus: AudioFocusRequest? = null; fun requestAudioFocus(request: AudioFocusRequest): Int { focus = request; requests++; return if (granted) AUDIOFOCUS_REQUEST_GRANTED else 0 }; fun abandonAudioFocusRequest(request: AudioFocusRequest): Int { abandons++; return 1 }; companion object { const val AUDIOFOCUS_GAIN_TRANSIENT = 2; const val AUDIOFOCUS_GAIN = 1; const val AUDIOFOCUS_REQUEST_GRANTED = 1 } }
