package org.llmasr.minimal.tts

import android.content.Context
import android.provider.Settings
import android.speech.tts.TextToSpeech as T
import android.speech.tts.Voice

/** Actual SDK adapter, Kotlin SDK-shaped controllable fake. Not Android Binder or engine execution. */
object AndroidSpeechClientTest {
    private fun setup(): Context {
        T.reset(); Settings.Secure.engine = "fixture.engine"
        val voice = Voice("fixture-local")
        T.offered = setOf(voice); T.preferred = voice
        return Context()
    }
    private fun initialize(client: AndroidSpeechClient): Boolean { var ready = false; client.initialize { ready = it }; return ready }
    @JvmStatic fun main(args: Array<String>) {
        val app = setup(); val client = AndroidSpeechClient(app)
        check(initialize(client), "platform-managed engine init success")
        check(T.texts.isEmpty(), "initialization never submits private text")
        check(client.configure(0.75f, 1.5f), "valid local voice and parameters")
        check(T.last!!.rate == 0.75f && T.last!!.pitch == 1.5f && T.rateCalls == 1 && T.pitchCalls == 1, "SDK setSpeechRate setPitch receive distinct values")
        var callback = ""; var success = false
        check(client.speak("合成固定测试", "generation-1") { id, ok -> callback = id; success = ok }, "explicit local speak")
        check(T.texts == listOf("合成固定测试") && T.queues == listOf(T.QUEUE_FLUSH), "only explicit request sends text")
        T.last!!.listener!!.onDone("generation-1")
        check(callback == "generation-1" && success, "current callback forwards identity")
        client.stop(); T.last!!.listener!!.onDone("generation-2")
        check(callback == "generation-1", "revoked SDK callback ignored")
        val sdk = T.last!!; client.shutdown()
        check(sdk.stops == 1 && sdk.shutdowns == 1 && app.audio.abandons == 1, "SDK stop shutdown focus release")
        run {
            val context = setup(); context.bindingAvailable = false
            val c = AndroidSpeechClient(context)
            check(initialize(c) && context.binds.isEmpty() && c.configure(1f, 1f), "platform-managed session works without Context bind identity")
            c.stop(); c.shutdown()
        }
        run {
            val context = setup(); val c = AndroidSpeechClient(context)
            check(initialize(c) && c.configure(1f, 1f), "single session initialized")
            check(c.speak("固定单次", "once") { _, _ -> }, "single session speak")
            check(!c.speak("不得重放", "twice") { _, _ -> } && T.texts.size == 1, "SDK session never automatically retries or replays")
            c.stop(); c.shutdown()
        }
        for (voice in listOf(Voice("network", isNetworkConnectionRequired = true), Voice("missing", features = setOf("notInstalled")),
                Voice("network-flag", features = setOf("networkTts")), Voice("unknown", features = setOf("futureFlag")), Voice(""))) {
            val context = setup(); T.offered = setOf(voice); T.preferred = voice
            val c = AndroidSpeechClient(context)
            check(initialize(c) && !c.configure(1f, 1f), "network missing unknown invalid voice rejected")
            check(!c.speak("不得发送合成测试", "blocked") { _, _ -> } && T.texts.isEmpty(), "unavailable voice never speak")
            c.stop(); c.shutdown()
        }
        for (which in listOf("voice", "rate", "pitch", "attributes", "listener", "focus")) {
            val context = setup(); val c = AndroidSpeechClient(context); check(initialize(c), "parameter failure initialized")
            when (which) { "voice" -> T.voiceResult = T.ERROR; "rate" -> T.rateResult = T.ERROR; "pitch" -> T.pitchResult = T.ERROR
                "attributes" -> T.attributesResult = T.ERROR; "listener" -> T.listenerResult = T.ERROR; "focus" -> context.audio.granted = false }
            val configured = c.configure(0.5f, 2f)
            if (which == "listener") check(configured && !c.speak("不得发送合成测试", "blocked") { _, _ -> }, "listener failure prevents speak")
            else check(!configured && !c.speak("不得发送合成测试", "blocked") { _, _ -> }, "SDK failed parameter/focus prevents speak")
            check(T.texts.isEmpty(), "SDK failure never sends text")
            c.stop(); c.shutdown()
        }
        for (which in listOf("bad-init", "locked", "screen-off")) {
            val context = setup()
            when (which) { "bad-init" -> T.initResult = T.ERROR
                "locked" -> context.keyguard.isKeyguardLocked = true; "screen-off" -> context.power.interactive = false }
            val c = AndroidSpeechClient(context); val ready = initialize(c)
            if (which in listOf("locked", "screen-off")) check(ready && !c.configure(1f, 1f), "locked/inactive screen denied")
            else check(!ready && !c.configure(1f, 1f), "bad platform initialization cannot configure or send")
            check(T.texts.isEmpty(), "unknown device never sends text"); c.stop(); c.shutdown()
        }
        run {
            val context = setup(); val c = AndroidSpeechClient(context); check(initialize(c) && c.configure(1f, 1f), "focus test configured")
            context.audio.focus!!.listener(-1)
            check(!c.speak("不得发送合成测试", "focus-lost") { _, _ -> } && T.texts.isEmpty(), "focus loss prevents subsequent speak")
            c.stop(); c.shutdown()
        }
        println("PASS actual Android speech adapter local voice rate pitch lifecycle privacy SDK-fake contracts")
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
