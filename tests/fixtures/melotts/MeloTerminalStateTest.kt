package org.llmasr.minimal.tts

import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest

/** Pinned AOSP29/35 Playback/File callback state transitions, not Android IO.
 * The deliberately retained opaque-race witness is a residual, not a fixed guarantee. */
object MeloTerminalStateTest {
    private class Callback(val file: Boolean, val v2: Boolean) : SynthesisCallback {
        private val lock = Any()
        private var status = 0
        private var started = false
        private var finished = false
        val events = ArrayList<String>()
        var stopOnData = false
        var beforeErrorLock: (() -> Unit)? = null
        var dataCalls = 0
        var errorCalls = 0
        var doneCalls = 0
        var throwAt = ""
        override val maxBufferSize = 8192
        override fun hasStarted(): Boolean = synchronized(lock) { started }
        override fun hasFinished(): Boolean = synchronized(lock) { finished }
        fun status(): Int = synchronized(lock) { status }
        private fun stoppedCode() = if (v2) -2 else -1
        fun stop() = synchronized(lock) {
            if (!finished && status != -2) { status = -2; events.add("stop") }
        }
        override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int = synchronized(lock) {
            if (throwAt == "start") throw IllegalStateException("synthetic callback transport")
            if (status == -2) return@synchronized stoppedCode()
            if (status != 0 || started) return@synchronized -1
            started = true
            0
        }
        override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int {
            dataCalls++
            if (throwAt == "data") throw IllegalStateException("synthetic callback transport")
            if (stopOnData) stop()
            return synchronized(lock) {
                // Playback checks status!=SUCCESS before its STOPPED branch, even V2.
                if (file && status == -2) stoppedCode() else if (status != 0) -1 else 0
            }
        }
        override fun error(errorCode: Int) {
            errorCalls++
            beforeErrorLock?.invoke()
            synchronized(lock) { if (!finished) status = errorCode }
        }
        override fun done(): Int = synchronized(lock) {
            doneCalls++
            if (throwAt == "done") throw IllegalStateException("synthetic callback transport")
            if (finished) return@synchronized -1
            if (status == -2) return@synchronized stoppedCode()
            if (file && status != 0) {
                events.add("error:$status") // File does not set mDone in its error branch.
                return@synchronized -1
            }
            finished = true
            events.add(if (status == 0) "success" else "error:$status")
            if (started) 0 else -1
        }
        fun frameworkFallback() { if (hasStarted() && !hasFinished()) done() }
    }
    @JvmStatic fun main(args: Array<String>) {
        val runtime = MeloRuntime.instance
        runtime.generate = { _, _ -> shortArrayOf(1,2,3) }
        when (args.single()) {
            "known-stop" -> for (file in listOf(false,true)) for (v2 in listOf(false,true)) for (early in listOf(false,true)) {
                val callback = Callback(file,v2)
                if (early) callback.stop() else callback.stopOnData = true
                MeloTextToSpeechService().onSynthesizeText(SynthesisRequest(),callback)
                check(callback.errorCalls == 0 && callback.doneCalls == 0) { "observed framework refusal must not receive engine error/done" }
                callback.frameworkFallback()
                check(callback.status() == -2 && callback.events == listOf("stop")) { "known-stop rewritten or repeated ${callback.events}" }
                check(callback.dataCalls == if (early) 0 else 1)
            }
            "owned-failure" -> for (file in listOf(false,true)) for (v2 in listOf(false,true)) for (beforeStart in listOf(false,true)) {
                runtime.generate = { _, _ -> throw java.io.IOException("synthetic product failure") }
                val callback = Callback(file,v2)
                val request = if (beforeStart) SynthesisRequest(speechRate=0) else SynthesisRequest()
                MeloTextToSpeechService().onSynthesizeText(request,callback)
                check(callback.errorCalls == 1) { "genuine failure must notify once with framework fallback" }
                callback.frameworkFallback()
                check(callback.events.size == 1 && callback.events[0].startsWith("error:")) { "genuine failure must notify once with framework fallback ${callback.events}" }
            }
            "success" -> for (file in listOf(false,true)) for (v2 in listOf(false,true)) {
                val callback=Callback(file,v2)
                MeloTextToSpeechService().onSynthesizeText(SynthesisRequest(),callback)
                callback.frameworkFallback()
                check(callback.events == listOf("success") && callback.doneCalls == 1 && !runtime.tasks.isBusy())
            }
            "callback-throws" -> for (at in listOf("start","data","done")) {
                val callback=Callback(false,false).also { it.throwAt=at }
                MeloTextToSpeechService().onSynthesizeText(SynthesisRequest(),callback)
                check(callback.errorCalls == 0 && callback.doneCalls == if (at == "done") 1 else 0) { "callback failure cannot replay error/done" }
            }
            "revisit-finished" -> for (file in listOf(false,true)) for (v2 in listOf(false,true)) {
                val callback=Callback(file,v2)
                val service=MeloTextToSpeechService()
                service.onSynthesizeText(SynthesisRequest(),callback)
                check(callback.hasFinished())
                service.onSynthesizeText(SynthesisRequest(speechRate=0),callback)
                service.onDestroy()
                check(callback.events == listOf("success") && callback.doneCalls == 1 && callback.errorCalls == 0)
            }
            "opaque-race-residual" -> for (file in listOf(false,true)) for (v2 in listOf(false,true)) {
                runtime.generate = { _, _ -> throw java.io.IOException("synthetic genuine error") }
                val callback=Callback(file,v2)
                callback.beforeErrorLock = { callback.stop() }
                MeloTextToSpeechService().onSynthesizeText(SynthesisRequest(),callback)
                callback.frameworkFallback()
                check(callback.events.size == 2 && callback.events[0] == "stop" && callback.events[1].startsWith("error:"))
                println("KNOWN RESIDUAL public stop/error race file=$file v2=$v2 events=${callback.events}")
            }
            else -> error("unknown mode")
        }
        println("PASS stateful callback limited contract ${args.single()}")
    }
}
