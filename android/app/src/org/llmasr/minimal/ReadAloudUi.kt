package org.llmasr.minimal

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.widget.EditText
import android.text.Editable
import android.text.TextWatcher
import org.llmasr.minimal.tts.AndroidSpeechClient
import org.llmasr.minimal.tts.MeloApp
import org.llmasr.minimal.tts.MeloReadAloud
import org.llmasr.minimal.tts.SystemReadAloud
import java.util.concurrent.atomic.AtomicBoolean

/** One Activity-owned editor survives repaints, never Bundle/process recreation. No ASR text input. */
class ReadAloudUi(private val activity: Activity, private val graph: () -> AppGraph,
    private val allowed: () -> Boolean, private val changed: Runnable) {
    private val workerChanged = WeakChange(changed)
    private class WeakChange(changed: Runnable) : Runnable {
        private val target = java.lang.ref.WeakReference(changed)
        override fun run() { target.get()?.run() }
    }
    private var field: EditText? = null
    private var system: SystemReadAloud? = null
    private var activeMelo: MeloApp? = null
    private var engine = 0 // Offline Melo is default. Merely visiting does not initialize a system engine.
    private var rate = 1f
    private var pitch = 1f
    private var token = AtomicBoolean(true)
    private var registered = false
    private var intentGeneration = 0L
    private fun invalidateActions() { if (intentGeneration != Long.MAX_VALUE) intentGeneration++ }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { stop() }
    }
    private fun editor(): EditText = field ?: EditText(activity).also {
        it.setInputType(android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        it.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI)
        it.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
        it.setSaveEnabled(false); it.setFreezesText(false); it.setMinLines(4); it.setMaxLines(8)
        it.setFilters(arrayOf(android.text.InputFilter.LengthFilter(192)))
        it.setHint("手动输入或粘贴要朗读的文字（最多 192 字）")
        it.contentDescription = "朗读文字"
        it.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                // Revoke synchronously, before delayed repaint or a retained confirm listener.
                stop()
                changed.run()
            }
            override fun afterTextChanged(text: Editable?) = Unit
        })
        field = it
    }
    fun render(ui: AppScreen.Page, settings: Runnable, models: Runnable) {
        ui.title("朗读")
        ui.text("仅朗读在此手动输入或粘贴的文字；不读取转写结果，不自动保存、分享或开始。")
        ui.editor(editor(), Runnable {})
        invalidateActions()
        val renderedGeneration = intentGeneration
        val renderedEngine = engine
        fun currentIntent(): Boolean = allowed() && renderedGeneration == intentGeneration && renderedEngine == engine
        val coordinator = graph().coordinator()!!
        val busy = coordinator.isBusy()
        val isolated = coordinator.isPoisoned()
        if (isolated) ui.text(coordinator.poisonStatus())
        ui.choices(arrayOf("MeloTTS · 离线", "Android 系统 TTS · 第三方引擎"), engine, allowed()) { target ->
            if (currentIntent() && engine != target) { stop(); engine = target; changed.run() }
        }
        ui.text(if (engine == 0) "MeloTTS：应用内离线合成，需安装独立 .melotts 模型包。" else
            "文字会交给 Android 系统管理的语音引擎；引擎由 Android 选择，可能不是默认引擎。仅使用系统标记可离线的可用语音，无法保证第三方引擎本身从不联网。先准备并显示本地声线，确认后才发送文字；无可用声线则失败，不自动安装，不在 Melo 与系统间回退。")
        val ready = engine == 1 && system?.state() == SystemReadAloud.State.READY
        if (ready) ui.text(system?.voiceDescription() ?: "")
        ui.action(if (ready) "确认系统朗读" else "开始朗读", allowed() && !isolated && (ready || !busy)) {
            if (currentIntent() && unlocked() && !coordinator.isPoisoned() && ready) {
                system?.confirm(); changed.run()
            } else if (currentIntent() && unlocked() && !coordinator.isPoisoned() && !coordinator.isBusy()) {
                val text = editor().text.toString()
                val lease = token
                val app = activity.applicationContext
                val gate = java.util.function.BooleanSupplier { lease.get() && unlocked(app) }
                val accepted = if (renderedEngine == 0) graph().meloReadAloud()?.also { activeMelo = it }?.start(text, gate) == true
                    else system().prepare(text, rate, pitch, gate)
                if (!accepted) message = "朗读未开始：请检查文字、模型、本地声线或等待其他任务结束。"
                else message = ""
                changed.run()
            }
        }
        ui.secondary("停止朗读", allowed(), Runnable { stop(); changed.run() })
        ui.text(message)
        if (engine == 0) {
            val melo = graph().meloReadAloud()
            ui.text(melo?.modelStatus() ?: "MeloTTS 不可用。")
            ui.text(when (melo?.state()) {
                MeloReadAloud.State.GENERATING -> "正在离线生成…"
                MeloReadAloud.State.PLAYING -> "正在朗读…"
                MeloReadAloud.State.STOPPING -> "正在停止，等待实际收尾…"
                MeloReadAloud.State.DONE -> "朗读完成。"
                MeloReadAloud.State.FAILED -> "朗读失败，请检查模型或缩短文字。"
                MeloReadAloud.State.STOPPED -> "朗读已停止。"
                else -> "等待手动开始。"
            })
            if (melo?.requestedAsrRelease() == true) ui.text("Melo 离线合成曾释放进程内 ASR 驻留；之后转写可在共用模型页重新准备。朗读无需准备 ASR。")
        } else ui.text(when (system?.state()) {
            SystemReadAloud.State.INITIALIZING -> "正在初始化系统 TTS…"
            SystemReadAloud.State.READY -> "本地声线已准备；请核对上方告知与声线，再点击确认。尚未发送文字。"
            SystemReadAloud.State.SPEAKING -> "正在系统朗读…"
            SystemReadAloud.State.STOPPING -> "正在停止，等待系统调用收尾…"
            SystemReadAloud.State.DONE -> "系统朗读完成。"
            SystemReadAloud.State.STOPPED -> "系统朗读已停止。"
            SystemReadAloud.State.FAILED -> "系统朗读失败：服务、本地声线、参数或音频焦点不可用；未回退。如果系统选择了本应用引擎，请切换到 MeloTTS · 离线，避免自身共享任务冲突。"
            else -> "系统 TTS 尚未初始化；只有手动开始才连接。"
        })
        ui.secondary("共用设置 · ASR / TTS", allowed(), settings)
        ui.secondary("共用模型管理 · ASR / TTS", allowed(), models)
    }
    private var message = ""
    private var pauseMessage = ""
    private fun system(): SystemReadAloud {
        system?.let { return it }
        val app = activity.applicationContext
        return SystemReadAloud(graph().coordinator()!!, { AndroidSpeechClient(app) }, workerChanged).also { system = it }
    }
    fun settings(ui: AppScreen.Page, enabled: Boolean) {
        ui.title("TTS · 朗读设置")
        val melo = graph().meloReadAloud()
        val pause = melo?.pauseMilliseconds() ?: 100
        ui.text("MeloTTS 基准停顿：$pause ms（持久保存；应用内和 Android Melo 引擎共用，下一次朗读生效）")
        val pauses = (0..200 step 25).toList()
        ui.choices(pauses.map { "$it ms" }.toTypedArray(), pauses.indexOf(pause), enabled) { index ->
            if (enabled && index in pauses.indices) {
                pauseMessage = if (melo?.setPauseMilliseconds(pauses[index]) == true) "停顿设置已保存，下次朗读生效。" else "停顿设置未保存，请重试。"
                changed.run()
            }
        }
        ui.text("逗号/顿号 ×1.5：${pause * 1.5} ms；分号/冒号 ×2.5：${pause * 2.5} ms；句末/省略号/换行 ×4：${pause * 4} ms。连续标点取最大；末尾及无可读段不加静音；0 关闭额外停顿。44100 Hz 下四舍五入到整帧。")
        ui.secondary("恢复 Melo 停顿默认值（100 ms）", enabled) {
            if (enabled) { pauseMessage = if (melo?.resetPause() == true) "停顿默认值已保存。" else "停顿设置未保存，请重试。"; changed.run() }
        }
        ui.text(pauseMessage)
        ui.text("Android 系统引擎列表可手动选择本应用 MeloTTS；需先在模型页安装固定包。简体中文固定单音色（含中英混读），接受合法系统语速/音调请求，但这两个滑块不应用于 Melo，始终使用模型固定语速/音调。系统请求最多 1024 UTF-16 单元、3072 UTF-8 字节、120 秒音频；过长连续英文词/数字或单段音素超限明确失败，不自动删字或重试。App 本地模式仍最多 192 字/30 秒。本页系统客户端若选到本包会安全拒绝，请用 MeloTTS · 离线。不会自动设置系统默认引擎。")
        ui.text("作为 Android 标准引擎，本服务继承系统 Binder：其他 App 可请求文字合成、系统音频/静音播放及向调用方明确提供的文件描述符导出。action 匹配不是调用方鉴权。本 App 不自行保存文字/音频、不写历史、不新增网络权限；不能保证框架或外部调用方没有文件、播放或其他副作用。合成完成不代表系统播放结束；系统停止先由 Android 消音/停播，已进入的有界 native 合成可能继续到结束或下次本请求回调，不承诺立即中断。本地 Melo 模式原保障不变。")
        ui.text("Android 系统 TTS：语速与音调（pitch，不是情感）。本次页面实例生效，不保存文字或设置；重建恢复 1 倍。MeloTTS 暂不支持调节，保留已验证离线参数。")
        val values = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val labels = arrayOf("0.5 倍", "0.75 倍", "1 倍（默认）", "1.25 倍", "1.5 倍", "2 倍")
        ui.text("系统语速")
        ui.choices(labels, values.indexOfFirst { it == rate }, enabled) { index -> if (enabled && index in values.indices) { rate = values[index]; changed.run() } }
        ui.text("系统音调 · pitch")
        ui.choices(labels, values.indexOfFirst { it == pitch }, enabled) { index -> if (enabled && index in values.indices) { pitch = values[index]; changed.run() } }
        ui.secondary("恢复系统朗读默认值", enabled) { if (enabled) { rate = 1f; pitch = 1f; changed.run() } }
        ui.text("参数仅在下一次显式系统朗读时提交；分别检查 setSpeechRate / setPitch 成功，否则不朗读。实际效果取决于所选系统引擎。Melo 语速 / 音调：不支持调节。")
    }
    fun resume() {
        if (registered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") activity.registerReceiver(screenOff, filter)
        registered = true
    }
    fun pause() {
        stop()
        if (registered) { activity.unregisterReceiver(screenOff); registered = false }
    }
    fun stop() {
        invalidateActions()
        token.set(false); token = AtomicBoolean(true)
        system?.stop(); activeMelo?.stop(); activeMelo = null
    }
    fun destroy() { pause(); field?.setText(""); field = null }
    private fun unlocked(): Boolean = unlocked(activity)
    companion object {
        private fun unlocked(context: Context): Boolean {
            val key = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager?
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager?
            return key != null && !key.isKeyguardLocked && power != null && power.isInteractive
        }
    }
}
