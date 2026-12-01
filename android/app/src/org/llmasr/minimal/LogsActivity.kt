package org.llmasr.minimal

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import java.lang.ref.WeakReference
import org.llmasr.minimal.diagnostics.LogExportController
import org.llmasr.minimal.diagnostics.LogExportPage
import org.llmasr.minimal.diagnostics.RuntimeLogEvent
import org.llmasr.minimal.diagnostics.RuntimeLogStore
import org.llmasr.minimal.diagnostics.RuntimeLogText
import org.llmasr.minimal.platform.ActivityWindow

/** Cache-only foreground viewer; graph's bounded lane owns provider IO. */
class LogsActivity : ComponentActivity() {
    private var pickerUnavailable = false
    private var graph: AppGraph? = null
    @Suppress("DEPRECATION")
    private val windowBack = ActivityWindow.BackRegistration(this, this::onBackPressed)
    private var page: LogExportPage<Uri>? = null
    private lateinit var screen: AppScreen
    private var body = ""
    private var status = ""
    private var visible = false
    private var rendered: List<RuntimeLogEvent>? = null
    private val refresh = Refresh(this)
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    protected open override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        screen = AppScreen(this)
        setContentView(screen.view); ActivityWindow.configure(this, screen.view)
        try { AppGraph.install(applicationContext); graph = AppGraph.get() }
        catch (failure: java.io.IOException) {
            screen.show(AppScreen.Page("init").apply { text("初始化失败，请重新安装完整应用。") }); return
        }
        page = LogExportPage(graph!!.logExports())
        status = if (saved == null) "" else "页面重建，旧选择已失效，请重新导出。"
        present("", false)
    }
    @Suppress("DEPRECATION")
    private fun present(summary: String, canExport: Boolean) {
        screen.show(AppScreen.Page("logs").apply {
            secondary("返回", visible, Runnable { if (visible) onBackPressed() })
            title("运行日志")
            disclosure("日志说明", "App / 输入法共用固定事件日志，不含转写正文、录音、外部路径或原始异常。保留最近1000条；进程突然结束可能丢失未刷盘日志。时间含毫秒、时区及阶段耗时。")
            action("导出", visible && canExport, Runnable(::beginExport))
            text(status)
            text("导出到您选择的位置；云文件提供方可能联网同步。导出失败可能留下不完整外部文件，不会自动重试或删除该文件。")
            text(summary)
            scrollEnd("最新")
            selection(body)
        })
    }
    // Revoke the picker and restore HOME when needed before the controlled finish.
    @android.annotation.SuppressLint("MissingSuperCall")
    @Suppress("OVERRIDE_DEPRECATION", "NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onBackPressed() {
        page?.destroy() // Revoke unsubmitted picker; actual provider writes retain their owner.
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
    @Suppress("DEPRECATION") // The existing owner/request-code protocol must outlive the system picker.
    private fun beginExport() {
        if (!visible || page == null) return
        val ticket = page!!.begin(graph!!.runtimeLogStore()!!.snapshot())
        if (ticket == null) {
            status = if (pickerUnavailable) PICKER_UNAVAILABLE else "暂无日志或另一次导出尚未结束，请等待后重试。"
            present(summaryText, false); return
        }
        pickerUnavailable = false
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain").addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_TITLE, "qwen-asr-logs-" + System.currentTimeMillis() + ".txt")
        try { startActivityForResult(intent, ticket.requestCode) }
        catch (unavailable: RuntimeException) { page!!.abandon(true); pickerUnavailable = true; status = PICKER_UNAVAILABLE; present(summaryText, true) }
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS", "OVERRIDE_DEPRECATION", "DEPRECATION")
    protected open override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (page != null) page!!.result(request, if (result == RESULT_OK && data != null) data.data else null)
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    protected open override fun onResume() {
        super.onResume(); windowBack.resumed(); visible = true
        if (page == null) return
        page!!.foreground(true); present(summaryText, false); refresh.start()
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    protected open override fun onPause() {
        windowBack.paused()
        visible = false; if (page != null) page!!.foreground(false)
        refresh.stop(); super.onPause()
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    protected open override fun onDestroy() { if (page != null) page!!.destroy(); refresh.stop(); super.onDestroy() }
    private fun render() {
        if (!visible || graph == null || isFinishing || isDestroyed) return
        val snapshot = graph!!.runtimeLogStore()!!.snapshot()
        if (!snapshot.equals(rendered)) {
            val b = StringBuilder()
            for (e in snapshot) b.append(RuntimeLogText.event(e.kind)).append('\n').append(RuntimeLogStore.formatEvent(e)).append("\n\n")
            rendered = snapshot; body = b.toString()
        }
        val worker = graph!!.runtimeLogWorker()!!
        val local = worker.lastFailure()?.let { "\n本地保存异常：$it；新事件将触发重试。" } ?: "\n本地保存：无当前错误（异步刷盘）"
        summaryText = "最近 ${snapshot.size} / 1000 条；本进程淘汰 ${graph!!.runtimeLogStore()!!.droppedCount()} 条。\n" +
            "初始历史读取：${worker.recoveryStatus()}$local"
        val state = graph!!.logExports().state()
        status = if (pickerUnavailable) PICKER_UNAVAILABLE else RuntimeLogText.export(state)
        present(summaryText, snapshot.isNotEmpty() && !state.busy())
    }
    private var summaryText = ""
    private class Refresh(a: LogsActivity?) : Runnable {
        private val target = WeakReference(a)
        private val main = Handler(Looper.getMainLooper())
        fun start() { stop(); main.post(this) }
        fun stop() { main.removeCallbacks(this) }
        override fun run() {
            val a = target.get()
            if (a == null || !a.visible) return
            a.render(); main.postDelayed(this, 1000)
        }
    }
    companion object { private const val PICKER_UNAVAILABLE = "无法打开保存选择器，请返回后重试。" }
}
