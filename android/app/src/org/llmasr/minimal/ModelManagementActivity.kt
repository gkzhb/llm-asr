package org.llmasr.minimal

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.io.IOException
import java.lang.ref.WeakReference
import org.llmasr.minimal.model.ModelReadiness
import org.llmasr.minimal.model.ModelDeployment
import org.llmasr.minimal.model.SafModelSource
import org.llmasr.minimal.modelmanagement.ModelManagementState
import org.llmasr.minimal.modelmanagement.ModelOperationControl
import org.llmasr.minimal.modelmanagement.ModelPageSession
import org.llmasr.minimal.modelmanagement.ModelPickerTickets
import org.llmasr.minimal.modelmanagement.ModelUiText
import org.llmasr.minimal.task.TaskCoordinator
import org.llmasr.minimal.platform.ActivityWindow

/** Same public Activity identity and ASR owner protocol; TTS uses its separate fixed store. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class ModelManagementActivity : ComponentActivity() {
    private var graph: AppGraph? = null
    private val windowBack = ActivityWindow.BackRegistration(this, ::onBackPressed)
    private var page: ModelPageSession<Uri>? = null
    private lateinit var screen: AppScreen
    private var filesExpanded = false
    private var compatibilityExpanded = false
    private var maintenanceExpanded = false
    private var detailModel: String? = null
    @Volatile private var visible = false
    private var inspectNeeded = false
    private var receiverRegistered = false
    private val invalidation = UiRefresh(this)
    private val meloListener = Runnable(invalidation::onChange)
    private val meloUi = MeloUi(this, { graph!! }, { visible && unlocked() && !graph!!.coordinator()!!.isBusy() },
        { visible }, { !isFinishing && !isDestroyed }, ::toast)
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            page?.let { it.foreground(false); it.cancelOwn() }
            meloUi.stop()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    public override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        screen = AppScreen(this)
        setContentView(screen.view); ActivityWindow.configure(this, screen.view)
        try { AppGraph.install(applicationContext); graph = AppGraph.get() }
        catch (_: IOException) {
            val failure = AppScreen.Page("init"); failure.text("初始化失败，请重新安装完整应用。"); screen.show(failure); return
        }
        val g = graph!!
        page = ModelPageSession(g.pickerTickets(), g.modelManagement(), saved?.getString("modelOperation"))
        detailModel = saved?.getString("detailModel")
        meloUi.restore(saved)
        val initial = AppScreen.Page("models"); initial.title("模型管理"); screen.show(initial)
        if (saved != null) toast("页面已重建；旧目录选择结果失效，如有需要请重新选择。")
    }
    private fun unlocked(): Boolean {
        val key = getSystemService(KEYGUARD_SERVICE) as KeyguardManager?
        val power = getSystemService(POWER_SERVICE) as PowerManager?
        return key != null && power != null && !key.isKeyguardLocked && power.isInteractive
    }
    private fun chooseDirectory() = chooseModel(ModelPickerTickets.Mode.DIRECTORY)
    private fun chooseModel(mode: ModelPickerTickets.Mode) {
        val g = graph ?: return
        if (!visible || !unlocked() || g.coordinator()!!.isBusy()) return
        try {
            val code = page!!.beginPicker(mode)
            val intent = if (mode == ModelPickerTickets.Mode.ZIP)
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/zip").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/octet-stream"))
                else Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivityForResult(intent, code)
        } catch (_: RuntimeException) { page!!.abandonPicker(); toast("无法打开目录选择器，或已有选择未结束；请返回后重试。") }
    }
    public override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (meloUi.acceptResult(request, result, data)) return
        val session = page ?: return
        if (!ModelPickerTickets.isRequest(request)) return
        val mode = session.mode(request)
        if (mode == null) { toast("选择会话失效，请重新选择；未导入。"); return }
        val uri = if (result == RESULT_OK && data != null) data.data else null
        if (uri != null && mode == ModelPickerTickets.Mode.ZIP &&
            (uri.scheme != "content" || (data?.clipData != null && data.clipData!!.itemCount != 0))) {
            session.result(request, mode, null); toast("请选择单个可读取的本地模型 ZIP 文件；未导入。"); return
        }
        if (!session.result(request, mode, uri)) { toast("选择会话失效，请重新选择；未导入。"); return }
        if (uri == null) toast("已取消选择，模型与转写结果未改变。")
        consumePicker()
    }
    private fun consumePicker() {
        val session = page ?: return
        val g = graph!!
        session.foreground(visible && unlocked())
        if (!visible || !unlocked() || !session.hasDeferred()) return
        inspectNeeded = false
        if (!session.consumeTyped { selection -> g.modelManagement().startImport(if (selection.mode == ModelPickerTickets.Mode.ZIP)
                g.modelZipSource(selection.value) else SafModelSource(applicationContext.contentResolver, selection.value)) }) rejected()
        invalidation.onChange()
    }
    private fun confirmDelete() {
        val target = visibleModel() ?: run { rejected(); return }
        val epoch = target.readiness.epoch()
        val identity = target.installationId
        val confirmation = graph!!.modelManagement().confirmation(target.key)
        val snapshot = graph!!.modelManagement().snapshotFor(detailModel) ?: run { rejected(); return }
        val estimate = if (snapshot.installedBytes < 0 || snapshot.orphanPartBytes < 0) -1 else snapshot.installedBytes + snapshot.orphanPartBytes
        AlertDialog.Builder(this).setTitle("删除内部模型？")
            .setMessage("删除本应用内部模型副本及未完成导入文件？预计释放约 " + ModelUiText.bytes(estimate) + "。\n若删除当前选用模型，App 和语音输入法需明确选用其他已安装模型或重新导入。不会删除外部源目录、转写文本或导出文件；未知文件保留，删除不是安全擦除。")
            .setNegativeButton("保留", null).setPositiveButton("确认删除") { _, _ ->
                if (visible && unlocked()) {
                    val current = visibleModel()
                    if (current == null || target.key != detailModel || current.readiness.epoch() != epoch || identity != current.installationId) {
                        toast("模型已变化，请刷新后重新确认。"); inspectNeeded = true
                    } else if (graph!!.modelManagement().startDeleteIdentity(target.key, identity, confirmation, epoch)) page!!.adoptStarted() else rejected()
                    invalidation.onChange()
                }
            }.show()
    }
    private fun rejected() = toast("任务忙、模型已变化或未能启动；请等待后重试（不排队）。")
    private fun toast(value: String) { Toast.makeText(this, value, Toast.LENGTH_LONG).show() }
    private fun render() {
        val g = graph ?: return
        if (!visible || isDestroyed || isFinishing) return
        val session = page!!
        var ownerBusy = g.coordinator()!!.isBusy()
        if (inspectNeeded && !ownerBusy && !session.hasDeferred() && unlocked()) {
            inspectNeeded = false; g.modelManagement().refreshInspect(); ownerBusy = g.coordinator()!!.isBusy()
        }
        val presentation = g.modelManagement().pagePresentation(detailModel, g.modelAccess()!!.residentSnapshot())
        val detail = presentation.detail
        if (detailModel != null && detail == null) { detailModel = null; toast("模型已变化，请重新选择。") }
        val ui = AppScreen.Page(if (detailModel == null) "models" else "model:$detailModel")
        ui.secondary("返回", true, ::onBackPressed); ui.title("模型管理"); ui.title("ASR · 转写模型")
        ui.text("兼容 Qwen3-ASR-0.6B · MNN · CPU / 实验性 OpenCL。自定义模型精度为导入者声明，不代表数学验证或可信来源认证。")
        if (detailModel == null || detail == null) presentList(ui, presentation, ownerBusy)
        else presentDetail(ui, detail, ownerBusy, detailModel!!)
        ui.text(if (ownerBusy) if (session.ownsActive()) "本页任务占用共享任务锁；取消后仍需等待收尾。显示最近快照。"
            else "应用 / 输入法 / 另一管理页正在处理，完成后可管理模型。当前仅显示缓存概况。" else "空闲 · 所有写操作仍会重新检查共享任务锁。")
        ui.text(presentation.importText); ui.text(presentation.taskText)
        val active = g.modelManagement().opControl().peekActive()
        if (session.ownsActive() && active != null && active.kind != ModelOperationControl.Kind.DELETE)
            ui.secondary("取消操作", session.cancellable()) { if (visible) { session.cancelOwn(); invalidation.onChange() } }
        if (detailModel == null) meloUi.renderModels(ui, !ownerBusy && visible && unlocked())
        screen.show(ui)
        if (session.ownsActive() && ownerBusy && unlocked()) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun presentList(ui: AppScreen.Page, presentation: ModelUiText.PagePresentation, busy: Boolean) {
        for (card in presentation.cards) {
            val key = card.key
            ui.action(card.text, true) {
                if (visible && detailModel == null) {
                    detailModel = key; filesExpanded = false; maintenanceExpanded = false
                    graph!!.modelManagement().showDetail(key); invalidation.onChange()
                }
            }
        }
        if (presentation.cards.isEmpty()) ui.text("正在读取模型目录……")
        ui.action("导入 ZIP", !busy) { chooseModel(ModelPickerTickets.Mode.ZIP) }
        ui.secondary("兼容入口", true) { if (visible) { compatibilityExpanded = !compatibilityExpanded; render() } }
        if (compatibilityExpanded) ui.secondary("兼容目录…", !busy, ::chooseDirectory)
        ui.text("导入不自动切换模型；云来源可能联网。取消需等待读取与清理结束。")
        ui.disclosure("导入说明", "ZIP 支持固定包或受控七资产变体。目录仅修复旧部署。先审核再逐文件发布，不是整包回滚；私有 ZIP 另占存储。可用存储不是 RAM。")
    }
    private fun currentDetail(key: String): Boolean = visible && !isDestroyed && !isFinishing && key == detailModel && unlocked()
    private fun detailAction(key: String, action: Runnable) { if (currentDetail(key)) { action.run(); invalidation.onChange() } }
    private fun presentDetail(ui: AppScreen.Page, detail: ModelUiText.DetailPresentation, busy: Boolean, key: String) {
        ui.secondary("返回模型列表", true, ::onBackPressed)
        ui.action(if (detail.selected) "已选用" else "选用", !busy && !detail.selected) { detailAction(key) {
            if (!graph!!.modelManagement().startSelect(key)) rejected()
        } }
        ui.text(detail.readinessText); ui.disclosure("展开 / 收起清单说明", "逐文件预期 SHA-256 与检查结果见下方")
        ui.title("内部存储"); ui.text(detail.storageText); ui.text(detail.riskText)
        ui.secondary("维护与说明", true) { if (currentDetail(key)) { maintenanceExpanded = !maintenanceExpanded; render() } }
        if (maintenanceExpanded) {
            ui.text("恢复证明不重新计算 SHA；启动仅恢复文件证明。CPU / OpenCL 准备后 App 与输入法共享同一驻留实例；OpenCL 使用 CPU 音频编码、算子可能回退 CPU。释放忙时延后。")
            ui.secondary("恢复证明", !busy) { detailAction(key) { restoreOrVerify(false) } }
        }
        ui.action("准备", !busy && detail.canPrepare) { detailAction(key) { if (!graph!!.asrOperation()!!.startPrepare()) rejected() } }
        ui.secondary("释放", true) { detailAction(key) { graph!!.asrOperation()!!.startRelease() } }
        ui.secondary("校验", !busy && detail.canVerify) { detailAction(key) { restoreOrVerify(true) } }
        ui.secondary("文件详情", true) { if (currentDetail(key)) { filesExpanded = !filesExpanded; render() } }
        if (filesExpanded) ui.selection(detail.filesText)
        ui.secondary("删除… / 重试删除…", !busy && detail.canDelete) { if (currentDetail(key)) confirmDelete() }
        ui.text("只删除受管清单与 .part；未知项保留、不递归，删除不是安全擦除。删除继续时不可撤销。")
    }
    private fun restoreOrVerify(verify: Boolean) {
        val target = visibleModel() ?: run { rejected(); return }
        if (verify) {
            if (graph!!.modelManagement().startVerify(target.key, target.installationId)) page!!.adoptStarted() else rejected()
        } else if (!graph!!.modelManagement().startRestore(target.key, target.installationId)) rejected()
    }
    private fun visibleModel(): ModelDeployment? = graph?.modelManagement()?.detail(detailModel)
    public override fun onResume() {
        super.onResume(); windowBack.resumed(); visible = true
        val session = page ?: return
        val g = graph!!
        g.modelManagement().state().addListener(invalidation); g.readiness()!!.addListener(invalidation); g.coordinator()!!.addListener(invalidation)
        g.meloReadAloud()?.addListener(meloListener)
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screenOff, filter)
        receiverRegistered = true; session.foreground(unlocked())
        detailModel?.let { g.modelManagement().showDetail(it) }
        inspectNeeded = !session.ownsActive(); consumePicker(); meloUi.consume(); invalidation.onChange()
    }
    public override fun onPause() {
        windowBack.paused(); visible = false; meloUi.stop()
        if (page != null) {
            page!!.foreground(false)
            val g = graph!!
            g.modelManagement().state().removeListener(invalidation); g.readiness()!!.removeListener(invalidation); g.coordinator()!!.removeListener(invalidation)
            g.meloReadAloud()?.removeListener(meloListener); invalidation.detach()
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); super.onPause()
    }
    public override fun onStop() {
        page?.stopped(isChangingConfigurations)
        if (receiverRegistered) { unregisterReceiver(screenOff); receiverRegistered = false }
        super.onStop()
    }
    public override fun onSaveInstanceState(out: Bundle) {
        page?.let { out.putString("modelOperation", it.ownedId()) }
        out.putString("detailModel", detailModel); meloUi.save(out); super.onSaveInstanceState(out)
    }
    @android.annotation.SuppressLint("MissingSuperCall")
    override fun onBackPressed() {
        if (detailModel != null) { detailModel = null; invalidation.onChange(); return }
        val session = page
        if (session != null && session.cancellable()) {
            AlertDialog.Builder(this).setTitle("取消操作并离开？")
                .setMessage("已发布的完整文件保留；取消等待文件读取与清理结束，任务锁不会提前释放。")
                .setNegativeButton("留在此页", null).setPositiveButton("取消并返回") { _, _ -> session.cancelOwn(); returnHome() }.show()
        } else if (session != null && session.ownsActive()) {
            AlertDialog.Builder(this).setTitle("返回首页？").setMessage("操作继续；删除不可撤销，取消仍需等待真实收尾。")
                .setNegativeButton("留在此页", null).setPositiveButton("返回") { _, _ -> returnHome() }.show()
        } else returnHome()
    }
    private fun returnHome() {
        meloUi.stop(); meloUi.revoke()
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
    public override fun onDestroy() { page?.destroy(); meloUi.destroy(); invalidation.detach(); super.onDestroy() }
    /** Same weak/coalesced invalidation and no monitor held while controller admission runs. */
    private class UiRefresh(activity: ModelManagementActivity) : ModelManagementState.Listener, ModelReadiness.Listener,
        TaskCoordinator.Listener, Runnable {
        private val target = WeakReference(activity)
        private val main = Handler(Looper.getMainLooper())
        private var lastRender = 0L
        @Synchronized override fun onChange() {
            val a = target.get() ?: return
            val g = a.graph ?: return
            if (!a.visible) return
            val snapshot = g.modelManagement().state().current()
            val immediate = snapshot.isTerminalPhase() || !g.coordinator()!!.isBusy()
            main.removeCallbacks(this)
            main.postDelayed(this, if (immediate) 0 else maxOf(0, 200 - (SystemClock.uptimeMillis() - lastRender)))
        }
        @Synchronized fun detach() { main.removeCallbacks(this) }
        override fun run() {
            val a = target.get()
            synchronized(this) { lastRender = SystemClock.uptimeMillis() }
            if (a != null && a.visible) a.render()
        }
    }
}
