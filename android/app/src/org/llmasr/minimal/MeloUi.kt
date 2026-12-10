package org.llmasr.minimal

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.llmasr.minimal.tts.MeloApp
import org.llmasr.minimal.tts.MeloReadAloud
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import java.util.function.Supplier

/** Activity-local route/picker adapter. Worker callbacks capture only a revocable token. */
class MeloUi(
    private val activity: Activity,
    private val graph: Supplier<AppGraph>,
    private val canTranscribe: BooleanSupplier,
    private val foreground: BooleanSupplier,
    private val onTranscribePage: BooleanSupplier,
    private val toast: java.util.function.Consumer<String>,
) {
    private var pending = 0
    private var deferred: Uri? = null
    private var selectionFailure = false
    private var pickerInvalid = false
    private var active: MeloApp? = null
    private var visibility = AtomicBoolean(true)

    fun restore(state: Bundle?) {
        if (state == null) return
        val high = state.getInt("meloHighWater", FIRST - 1)
        synchronized(MeloUi::class.java) {
            if (high < FIRST - 1 || high > LAST) pickerInvalid = true
            else highWater = maxOf(highWater, high)
        }
    }

    fun save(out: Bundle) {
        synchronized(MeloUi::class.java) {
            out.putInt("meloHighWater", if (pickerInvalid) -1 else highWater)
        }
    }

    fun render(ui: AppScreen.Page, text: String, available: Boolean) {
        val melo = graph.get().meloReadAloud() ?: return
        active = melo
        val state = melo.state()
        val supported = MeloReadAloud.mayRead(text)
        val token = visibility
        ui.secondary("朗读结果", available && melo.modelPresent() && melo.readableHere() && supported) {
            if (canTranscribe.asBoolean && !melo.start(graph.get().appState()!!.lastText(), token::get))
                toast.accept("朗读未开始：请解锁、结束其他任务或将文字缩短至 192 字以内。")
        }
        if (state == MeloReadAloud.State.GENERATING || state == MeloReadAloud.State.PLAYING || state == MeloReadAloud.State.STOPPING)
            ui.secondary("停止朗读", foreground.asBoolean && state != MeloReadAloud.State.STOPPING, melo::stop)
        ui.secondary("安装 MeloTTS 模型", available && melo.readableHere() && !melo.modelPresent() && !melo.importing(), ::choose)
        if (melo.importing()) ui.secondary("取消安装", foreground.asBoolean, melo::cancelImport)
        ui.text(melo.modelStatus())
        if (text.isNotEmpty() && !supported) ui.text("朗读最多支持 192 个 UTF-16 单元；请缩短或检查文字。")
        if (melo.requestedAsrRelease()) ui.text("朗读会释放驻留的 ASR 模型；若转写提示未准备，请回「模型」重新准备。")
        when (state) {
            MeloReadAloud.State.GENERATING -> ui.text("正在离线生成朗读音频…")
            MeloReadAloud.State.PLAYING -> ui.text("正在朗读…")
            MeloReadAloud.State.STOPPING -> ui.text("正在停止朗读，等待实际收尾…")
            MeloReadAloud.State.STOPPED -> ui.text("朗读已停止。")
            MeloReadAloud.State.DONE -> ui.text("朗读完成。")
            MeloReadAloud.State.FAILED -> ui.text("朗读未完成。请检查模型是否已安装，或缩短文字后重试。")
            MeloReadAloud.State.IDLE -> Unit
        }
    }

    fun stop() {
        visibility.set(false)
        visibility = AtomicBoolean(true)
        active?.let { it.stop(); it.cancelImport() }
    }

    fun destroy() {
        stop()
        visibility.set(false)
        revoke()
    }

    private fun choose() {
        val melo = graph.get().meloReadAloud() ?: return
        if (!canTranscribe.asBoolean || !melo.readableHere() || melo.importing() || melo.modelPresent() ||
            pending != 0 || deferred != null) return
        synchronized(MeloUi::class.java) {
            if (pickerInvalid || highWater >= LAST) {
                toast.accept("MeloTTS 选择次数已达上限，请重启应用。")
                return
            }
            pending = ++highWater
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivityForResult(intent, pending)
        } catch (_: RuntimeException) {
            revoke()
            toast.accept("无法打开模型文件选择器。")
        }
    }

    fun revoke() { pending = 0; deferred = null; selectionFailure = false }

    fun consume() {
        if (!foreground.asBoolean || !onTranscribePage.asBoolean) return
        if (selectionFailure) {
            revoke()
            toast.accept("未选择有效的 MeloTTS 模型文件；请只选择一个本地模型包。")
            return
        }
        val selected = deferred ?: return
        revoke()
        // Bound method reference captures the token, not this Activity-local controller.
        val token = visibility
        val melo = graph.get().meloReadAloud()
        if (melo == null || !melo.install(selected, token::get))
            toast.accept("未安装 MeloTTS，请在解锁且无其他任务时重新选择。")
    }

    fun acceptResult(request: Int, code: Int, data: Intent?): Boolean {
        if (request < FIRST || request > LAST) return false
        if (request != pending || !onTranscribePage.asBoolean) return true
        pending = 0
        if (code == Activity.RESULT_CANCELED) return true
        val uri = if (code == Activity.RESULT_OK) selectedUri(data) else null
        deferred = uri
        selectionFailure = uri == null
        consume()
        return true
    }

    /** No coercion, extra-stream fallback or multi-selection; compare exact encoded URI identity. */
    private fun selectedUri(data: Intent?): Uri? {
        return try {
            val direct = data?.data
            val clip = data?.clipData
            val selected = if (clip == null) direct else {
                if (clip.itemCount != 1) return null
                val item = clip.getItemAt(0)
                if (item.intent != null || item.text != null || item.htmlText != null) return null
                val single = item.uri ?: return null
                if (direct != null && direct.toString() != single.toString()) return null
                single
            }
            selected?.takeIf { it.scheme == "content" }
        } catch (_: RuntimeException) {
            // Malformed provider parcel/selection is never shown or opened.
            null
        }
    }

    companion object {
        private const val FIRST = 4000
        private const val LAST = 4999
        private var highWater = FIRST - 1
    }
}
