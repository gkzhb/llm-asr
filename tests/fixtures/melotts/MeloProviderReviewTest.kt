package org.llmasr.minimal.tts

import android.speech.tts.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Fixed AOSP callback stop-before-start semantics; no Android runtime claim. */
object MeloProviderReviewTest {
    private class Callback(@Volatile var stopped: Boolean = false) : SynthesisCallback {
        override val maxBufferSize = 8192
        var errors = 0; var dones = 0; var starts = 0; var chunks = 0
        var successfulDone = false
        var stopOnChunk = false
        var startResult = 0
        override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int { starts++; return if (stopped) -1 else startResult }
        override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int { chunks++; if (stopOnChunk) stopped = true; return if (stopped) -1 else 0 }
        override fun done(): Int { dones++; successfulDone = !stopped && errors == 0; return if (stopped) -1 else 0 }
        override fun error(errorCode: Int) { errors++ }
    }
    @JvmStatic fun main(args: Array<String>) {
        val runtime = MeloRuntime.instance; val calls = AtomicInteger()
        runtime.generate = { _, _ -> calls.incrementAndGet(); shortArrayOf(1,2,3) }
        val service = MeloTextToSpeechService()
        when (args.single()) {
            "before-current" -> {
                service.onStop() // framework already stopped this exact callback, no current yet
                val callback = Callback(true)
                service.onSynthesizeText(SynthesisRequest(), callback)
                runtime.tasks.awaitFree()
                check(calls.get() == 0) { "stopped callback before current must not enter verify/native" }
                check(callback.chunks == 0 && callback.errors == 0 && callback.dones == 0)
                for (code in listOf(-1,-2)) {
                    val denied = Callback().also { it.startResult = code }
                    service.onSynthesizeText(SynthesisRequest(), denied)
                    check(calls.get() == 0 && denied.chunks == 0 && denied.errors == 0 && denied.dones == 0)
                }
                val next = Callback(); service.onSynthesizeText(SynthesisRequest(), next)
                check(next.successfulDone && calls.get() == 1) { "no sticky stop may reject next generation" }
            }
            "done-stopped" -> {
                val callback = object : SynthesisCallback {
                    override val maxBufferSize = 8192
                    var chunks = 0; var doneResult = 0
                    override fun start(sampleRateInHz:Int,audioFormat:Int,channelCount:Int)=0
                    override fun audioAvailable(buffer:ByteArray,offset:Int,length:Int):Int { chunks++; return 0 }
                    override fun error(errorCode:Int) {}
                    override fun done():Int { doneResult = -1; return -1 }
                }
                service.onSynthesizeText(SynthesisRequest(),callback)
                check(callback.chunks == 1 && callback.doneResult == -1 && !runtime.tasks.isBusy())
                val next=Callback();service.onSynthesizeText(SynthesisRequest(),next);check(next.successfulDone)
            }
            "callback-stop-native" -> {
                val entered = CountDownLatch(1); val release = CountDownLatch(1)
                val cancelledInNative = java.util.concurrent.atomic.AtomicBoolean()
                val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                runtime.generate = { _, cancelled ->
                    entered.countDown(); check(release.await(4,TimeUnit.SECONDS))
                    cancelledInNative.set(cancelled.asBoolean); shortArrayOf(1,2,3)
                }
                val callback = Callback()
                val caller = Thread {
                    try { service.onSynthesizeText(SynthesisRequest(),callback) }
                    catch (t: Throwable) { failure.set(t) }
                }
                try {
                    caller.start(); check(entered.await(4,TimeUnit.SECONDS))
                    callback.stopped = true; service.onStop()
                    check(runtime.tasks.isBusy()) { "framework stopped callback cannot release blocked native" }
                    val busy = Callback(); MeloTextToSpeechService().onSynthesizeText(SynthesisRequest(callerUid=3001),busy)
                    check(busy.errors == 1 && busy.chunks == 0)
                    release.countDown(); caller.join(4000); check(!caller.isAlive)
                    failure.get()?.let { throw it }
                    check(!cancelledInNative.get()) { "unidentified onStop cannot cancel native generation" }
                    check(callback.chunks == 1 && callback.errors == 0 && callback.dones == 0 && !callback.successfulDone)
                    runtime.generate = { _, _ -> shortArrayOf(1) }
                    val next = Callback(); service.onSynthesizeText(SynthesisRequest(),next)
                    check(next.successfulDone) { "callback-specific cancellation cannot poison next request" }
                } finally { release.countDown(); caller.join(4000); runtime.tasks.awaitFree() }
            }
            "release-order" -> {
                val releaseEntered = CountDownLatch(1); val allowRelease = CountDownLatch(1)
                val notify = org.llmasr.minimal.task.TaskCoordinator.Listener {
                    if (!runtime.tasks.isBusy()) { releaseEntered.countDown(); check(allowRelease.await(4, TimeUnit.SECONDS)) }
                }
                runtime.tasks.addListener(notify)
                val finished = CountDownLatch(1)
                val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                val callback = Callback()
                val caller = Thread {
                    try { service.onSynthesizeText(SynthesisRequest(), callback) }
                    catch (t: Throwable) { failure.set(t) }
                    finally { finished.countDown() }
                }
                try {
                    caller.start(); check(releaseEntered.await(4,TimeUnit.SECONDS))
                    val returnedBeforeRelease = finished.await(100,TimeUnit.MILLISECONDS)
                    allowRelease.countDown(); caller.join(4000); check(!caller.isAlive)
                    check(!returnedBeforeRelease) { "callback terminal must await exact owner release acknowledgement" }
                    failure.get()?.let { throw it }; check(callback.successfulDone)
                } finally { allowRelease.countDown(); caller.join(4000); runtime.tasks.removeListener(notify) }
            }
            "late-stop" -> {
                val first = Callback(); service.onSynthesizeText(SynthesisRequest(), first)
                check(first.successfulDone)
                val entered = CountDownLatch(1); val release = CountDownLatch(1)
                val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                val stillCurrent = java.util.concurrent.atomic.AtomicBoolean()
                runtime.generate = { _, cancelled ->
                    entered.countDown(); check(release.await(4, TimeUnit.SECONDS))
                    stillCurrent.set(!cancelled.asBoolean)
                    shortArrayOf(1,2,3)
                }
                val second = Callback()
                val worker = Thread {
                    try { service.onSynthesizeText(SynthesisRequest(callerUid=3000), second) }
                    catch (t: Throwable) { failure.set(t) }
                }
                try {
                    worker.start(); check(entered.await(4, TimeUnit.SECONDS))
                    // Delayed old-A stopImpl has no identity; it must not touch B.
                    service.onStop(); check(runtime.tasks.isBusy())
                    release.countDown(); worker.join(4000); check(!worker.isAlive)
                    failure.get()?.let { throw it }
                    check(stillCurrent.get() && second.successfulDone && second.chunks == 1) { "late A stop must not cancel B" }
                    val rejected = Callback().also { it.stopOnChunk = true }
                    service.onSynthesizeText(SynthesisRequest(), rejected)
                    check(rejected.chunks == 1 && !rejected.successfulDone && rejected.errors == 0 && rejected.dones == 0) { "own callback rejection must end B delivery" }
                } finally { release.countDown(); worker.join(4000); runtime.tasks.awaitFree() }
            }
            "sliders" -> {
                for (rate in listOf(1, 75, 125, 200, Int.MAX_VALUE)) {
                    val callback = Callback(); service.onSynthesizeText(SynthesisRequest(speechRate=rate,pitch=125),callback)
                    runtime.tasks.awaitFree()
                    check(callback.errors == 0 && callback.chunks == 1) { "positive Android sliders must allow fixed voice" }
                }
            }
            "long" -> {
                val callback = Callback(); service.onSynthesizeText(SynthesisRequest(charSequenceText="固定长段落。".repeat(40)), callback)
                runtime.tasks.awaitFree()
                check(callback.errors == 0 && calls.get() == 1) { "provider utterance over192 must synthesize once" }
            }
            "queue" -> {
                // No awaitFree between queued callbacks, nor a retry loop on busy.
                repeat(100) {
                    val callback = Callback(); service.onSynthesizeText(SynthesisRequest(),callback)
                    check(callback.errors == 0 && callback.chunks == 1) { "sequential QUEUE_ADD must not race prior ownership teardown" }
                    check(!runtime.tasks.isBusy()) { "success must return after own release" }
                }
            }
            else -> error("unknown review mode")
        }
        println("PASS review repair ${args.single()}")
    }
}
