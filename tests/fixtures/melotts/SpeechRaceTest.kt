package org.llmasr.minimal.tts

import android.content.Context
import android.provider.Settings
import android.speech.tts.TextToSpeech as T
import android.speech.tts.Voice
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Controlled real-adapter interleavings. No SDK services, text is fixed synthetic. */
object SpeechRaceTest {
    @JvmStatic fun main(args: Array<String>) {
        T.reset(); Settings.Secure.engine = "fixture.engine"
        val app = Context(); val voice = Voice("fixture-local")
        T.offered = setOf(voice); T.preferred = voice
        val client = AndroidSpeechClient(app)
        var ready = false; client.initialize { ready = it }
        check(ready && client.configure(1f, 1f), "race configured")
        when (args.single()) {
            "focus-gap" -> {
                var reads = 0
                fun hook() { reads++; if (reads == 2) app.audio.focus!!.listener(-1) else app.power.afterRead = ::hook }
                app.power.afterRead = ::hook
                val sent = client.speak("固定合成未发送", "race") { _, _ -> }
                check(!sent && T.texts.isEmpty(), "focus loss before admission must submit zero text")
                client.stop(); client.shutdown()
            }
            "focus-thread" -> {
                val release = CountDownLatch(1)
                T.stopHook = { check(release.await(3, TimeUnit.SECONDS), "unblock stop") }
                val done = CountDownLatch(1); val failure = AtomicReference<Throwable>()
                val thread = Thread({ try { app.audio.focus!!.listener(-1) } catch (t: Throwable) { failure.set(t) } finally { done.countDown() } }, "synthetic-main-focus")
                thread.start()
                try { check(done.await(200, TimeUnit.MILLISECONDS), "focus callback must never call or await SDK stop") }
                finally { release.countDown(); thread.join(3000) }
                failure.get()?.let { throw AssertionError("callback failure", it) }
                T.stopHook = null; client.stop(); client.shutdown()
            }
            "admitted" -> {
                val entered = CountDownLatch(1); val release = CountDownLatch(1); val returned = CountDownLatch(1)
                val gate = SystemReadAloud.Submission(java.util.function.BooleanSupplier { true })
                client.stop(); client.shutdown()
                val c = AndroidSpeechClient(app); c.bindRequest(gate); c.initialize { }; check(c.configure(1f, 1f), "admitted configured")
                T.speakHook = { entered.countDown(); check(release.await(3, TimeUnit.SECONDS), "release blocked SDK speak") }
                val failure = AtomicReference<Throwable>()
                Thread { try { c.submit("已准入固定文本", "admitted", gate) { _, _ -> } } catch (t: Throwable) { failure.set(t) } finally { returned.countDown() } }.start()
                try {
                    check(entered.await(3, TimeUnit.SECONDS), "SDK speak is really blocked after admission")
                    app.audio.focus!!.listener(-1)
                    check(gate.cancelled() && gate.wasSubmitted(), "post-admission focus callback returns without SDK lock and keeps sent fact")
                } finally { release.countDown(); check(returned.await(3, TimeUnit.SECONDS), "SDK returns") }
                failure.get()?.let { throw AssertionError("send worker failure", it) }
                T.speakHook = null; c.stop(); c.shutdown()
            }
            "other-local" -> {
                client.stop(); client.shutdown(); T.reset()
                val english = Voice("english-only", java.util.Locale.ENGLISH)
                T.offered = setOf(english); T.preferred = Voice("unusable-default", isNetworkConnectionRequired = true)
                val c = AndroidSpeechClient(app); c.initialize { }
                check(c.configure(1f, 1f), "only installed non-Chinese local voice must be selectable")
                c.stop(); c.shutdown()
            }
            else -> throw AssertionError("unknown mode")
        }
        println("PASS actual SDK adapter race ${args.single()}")
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
