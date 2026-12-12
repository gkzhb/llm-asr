package org.llmasr.minimal.tts

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** Controlled UI SDK-client fake; actual AndroidSpeechClient has separate SDK-shaped tests. */
@Suppress("UNUSED_PARAMETER")
class AndroidSpeechClient(app: Context) : SystemReadAloud.Client {
    init { creations++; last = this }
    companion object {
        var creations = 0
        var enabled = false
        var delayedInit = false
        var stopOk = true
        var last: AndroidSpeechClient? = null
        val texts = CopyOnWriteArrayList<String>()
        fun reset() { enabled = true; delayedInit = false; stopOk = true; last = null; texts.clear() }
    }
    val initEntered = CountDownLatch(1)
    var ready: ((Boolean) -> Unit)? = null
    var completion: ((String, Boolean) -> Unit)? = null
    override fun initialize(ready: (Boolean) -> Unit) { this.ready = ready; initEntered.countDown(); if (!delayedInit) ready(enabled) }
    override fun configure(rate: Float, pitch: Float) = enabled
    override fun voiceDescription() = "固定合成本地声线"
    override fun speak(text: String, id: String, complete: (String, Boolean) -> Unit): Boolean {
        texts.add(text); completion = complete; complete(id, true); return true
    }
    override fun stop() = stopOk
    override fun shutdown() = Unit
}
