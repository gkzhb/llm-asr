package org.llmasr.minimal

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.llmasr.minimal.tts.MeloApp
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import java.util.function.Supplier

/** Activity-local route/picker adapter. Worker callbacks capture only a revocable token. */
class MeloUi(
    private val activity: Activity,
    private val graph: Supplier<AppGraph>,
    private val canManage: BooleanSupplier,
    private val foreground: BooleanSupplier,
    private val onModelPage: BooleanSupplier,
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

    fun renderModels(ui: AppScreen.Page, available: Boolean) {
        val melo = graph.get().meloReadAloud() ?: return
        active = melo
        ui.title("TTS · 朗读模型")
        ui.text("MeloTTS 中英单音色 · 独立 .melotts 固定包；不是 ASR 模型，不合并权重。已安装 v34 模型直接复用，无需重新导入。")
        ui.secondary("安装 MeloTTS 模型", available && melo.readableHere() && !melo.modelPresent() && !melo.importing(), ::choose)
        if (melo.importing()) ui.secondary("取消安装", foreground.asBoolean, melo::cancelImport)
        ui.text(melo.modelStatus())
        ui.disclosure("MeloTTS 固定文件清单", melo.modelFiles())
        ui.text("系统 TTS 使用系统已安装的本地声线；本应用不下载、不导入系统声线。系统引擎不是本应用模型。")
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
        if (!canManage.asBoolean || !melo.readableHere() || melo.importing() || melo.modelPresent() ||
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
        if (!foreground.asBoolean || !onModelPage.asBoolean) return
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
        if (request != pending || !onModelPage.asBoolean) return true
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
