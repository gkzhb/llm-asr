@file:Suppress("UNUSED_PARAMETER")
package android.provider

import android.content.ContentResolver
object Settings { object Secure { const val TTS_DEFAULT_SYNTH = "tts_default_synth"; var engine: String? = "fixture.engine"; fun getString(resolver: ContentResolver, name: String): String? = engine } }
