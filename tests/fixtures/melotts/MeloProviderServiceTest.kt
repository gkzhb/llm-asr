package org.llmasr.minimal.tts

import android.speech.tts.*
import android.content.Intent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object MeloProviderServiceTest {
    private class Callback(override val maxBufferSize: Int = 3) : SynthesisCallback {
        val bytes = ArrayList<Byte>()
        var errors = 0; var dones = 0; var starts = 0
        var failChunk = false
        var chunkHook: (() -> Unit)? = null
        var frameworkStopped = false
        val caller = Thread.currentThread()
        private fun thread() { check(Thread.currentThread() === caller) { "callback escaped synthesis thread" } }
        override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int {
            thread(); check(sampleRateInHz == 44100 && audioFormat == 2 && channelCount == 1); starts++; return 0
        }
        override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int {
            thread(); check(length in 2..maxBufferSize && length % 2 == 0 && offset == 0)
            for (i in 0 until length) bytes.add(buffer[i]); chunkHook?.invoke()
            return if (failChunk || frameworkStopped) -1 else 0
        }
        override fun hasStarted(): Boolean = starts > 0
        override fun hasFinished(): Boolean = dones > 0
        fun frameworkFallback() { if (hasStarted() && !hasFinished()) done() }
        override fun done(): Int { thread(); dones++; return if (frameworkStopped) -1 else 0 }
        override fun error(errorCode: Int) { thread(); check(dones == 0); errors++ }
    }
    @JvmStatic fun main(args: Array<String>) {
        val runtime = MeloRuntime.instance
        val service = MeloTextToSpeechService()
        check(service.onStartCommand(Intent("wrong"), 0, 42) == 2 && service.stoppedStart == 42)
        check(service.onBind(null) == null && service.onBind(Intent("wrong")) == null)
        check(service.onBind(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)) != null)
        check(service.onGetVoices().single().name == MeloTextToSpeechService.VOICE)
        check(service.onGetVoices().none { it.isNetworkConnectionRequired })
        check(service.onIsLanguageAvailable("zho", "CHN", "") == 1)
        check(service.onIsLanguageAvailable("eng", "USA", "") == -2)
        check(service.onIsLanguageAvailable("zho", "TWN", "") == -2)
        check(service.onIsLanguageAvailable("zho", "CHN", "x") == -2)
        val good = Callback()
        service.onSynthesizeText(SynthesisRequest(), good)
        runtime.tasks.awaitFree()
        check(good.errors == 0 && good.dones == 1 && good.starts == 1)
        check(good.bytes.toByteArray().contentEquals(byteArrayOf(0,-128,-1,-1,0,0,-1,127)))
        for (bad in listOf(SynthesisRequest(speechRate=0), SynthesisRequest(speechRate=-1), SynthesisRequest(pitch=0),
            SynthesisRequest(pitch=-1), SynthesisRequest(language="eng"), SynthesisRequest(voiceName="unknown"),
            SynthesisRequest(charSequenceText=" "), SynthesisRequest(charSequenceText="x".repeat(1025)), SynthesisRequest(callerUid=1000))) {
            val callback = Callback(); service.onSynthesizeText(bad, callback)
            check(callback.errors == 1 && callback.dones == 1 && callback.bytes.isEmpty())
        }
        runtime.installed = false
        check(service.onGetVoices().isEmpty()); check(service.onIsLanguageAvailable("zho","CHN", "") == -1)
        val missing = Callback(); service.onSynthesizeText(SynthesisRequest(), missing); missing.frameworkFallback(); check(missing.errors == 1 && missing.bytes.isEmpty())
        runtime.installed = true
        for (mode in listOf("size", "chunk", "stop")) {
            val callback = Callback(if (mode == "size") 1 else 3)
            callback.failChunk = mode == "chunk"
            if (mode == "stop") callback.chunkHook = { callback.frameworkStopped = true; service.onStop() }
            service.onSynthesizeText(SynthesisRequest(), callback); runtime.tasks.awaitFree()
            if (mode == "size") check(callback.errors == 1 && callback.dones == 1)
            else { check(callback.errors == 0 && callback.dones == 0); callback.frameworkFallback() }
            if (mode != "size") check(callback.bytes.size == 2)
        }
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val error = AtomicReference<Throwable?>()
        runtime.generate = { _, _ -> entered.countDown(); check(release.await(4, TimeUnit.SECONDS)); shortArrayOf(1) }
        val thread = Thread {
            try { val callback = Callback(); service.onSynthesizeText(SynthesisRequest(), callback); check(callback.errors == 1 && callback.bytes.isEmpty()) }
            catch (t: Throwable) { error.set(t) }
        }
        try {
            thread.start(); check(entered.await(4,TimeUnit.SECONDS))
            val other = MeloTextToSpeechService(); val busy = Callback()
            other.onSynthesizeText(SynthesisRequest(callerUid=3000), busy); check(busy.errors == 1 && busy.bytes.isEmpty())
            service.onDestroy(); thread.join(4000); check(!thread.isAlive); check(runtime.tasks.isBusy())
            check(service.onBind(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)) == null)
        } finally { release.countDown(); thread.join(4000); runtime.tasks.awaitFree() }
        error.get()?.let { throw it }
        println("PASS actual SDK-shaped service PCM/chunks/thread/metadata/locale/parameters/self-route/busy/stop/destroy")
    }
}
