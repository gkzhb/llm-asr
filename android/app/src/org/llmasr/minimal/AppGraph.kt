package org.llmasr.minimal

import android.content.Context
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.ArrayList
import org.json.JSONArray
import org.json.JSONObject
import org.llmasr.minimal.asr.InferenceAdapter
import org.llmasr.minimal.asr.JniNativeTranscription
import org.llmasr.minimal.asr.LoggingInferencePhaseListener
import org.llmasr.minimal.audio.WaveInput
import org.llmasr.minimal.diagnostics.LogExportController
import org.llmasr.minimal.diagnostics.RuntimeLogEventKind
import org.llmasr.minimal.diagnostics.RuntimeLogPersistence
import org.llmasr.minimal.diagnostics.RuntimeLogSource
import org.llmasr.minimal.diagnostics.RuntimeLogStore
import org.llmasr.minimal.diagnostics.RuntimeLogWorker
import org.llmasr.minimal.ime.ImeBackend
import org.llmasr.minimal.ime.ImeController
import org.llmasr.minimal.model.FixedModelPackage
import org.llmasr.minimal.model.SafModelZipSource
import org.llmasr.minimal.model.ModelSource
import org.llmasr.minimal.model.ModelAccess
import org.llmasr.minimal.model.ModelCatalog
import org.llmasr.minimal.model.ModelResidency
import org.llmasr.minimal.model.InferenceBackend
import org.llmasr.minimal.asr.NativeTranscription
import org.llmasr.minimal.model.ModelVerification
import org.llmasr.minimal.model.AndroidModelVerificationIo
import org.llmasr.minimal.model.ModelEntry
import org.llmasr.minimal.model.ModelManifest
import org.llmasr.minimal.model.ModelReadiness
import org.llmasr.minimal.model.ModelRepository
import org.llmasr.minimal.modelmanagement.ModelManagementController
import org.llmasr.minimal.modelmanagement.ModelManagementState
import org.llmasr.minimal.modelmanagement.ModelOperationControl
import org.llmasr.minimal.modelmanagement.ModelPickerTickets
import org.llmasr.minimal.platform.OperationContext
import org.llmasr.minimal.task.TaskCoordinator
import org.llmasr.minimal.transcription.AppReportWriter
import org.llmasr.minimal.transcription.AppState
import org.llmasr.minimal.transcription.LiveRecordingSession
import org.llmasr.minimal.transcription.AsrOperation
import org.llmasr.minimal.transcription.TextExportController

/** Process-singleton application-context wiring. Publish only after startup admission. */
class AppGraph private constructor(private val context: OperationContext?, private val coordinator: TaskCoordinator?,
    private val modelRepository: ModelRepository?, private val appState: AppState?,
    private val textExport: TextExportController<android.net.Uri>?, private val asrOperation: AsrOperation?,
    private val readiness: ModelReadiness?, private val modelAccess: ModelAccess?, private val catalog: ModelCatalog?,
    private val runtimeLogStore: RuntimeLogStore?, private val runtimeLogWorker: RuntimeLogWorker?,
    private val imeBackend: ImeBackend, private val liveSession: LiveRecordingSession) {
    private val modelState = ModelManagementState()
    private val modelControl = ModelOperationControl()
    private val modelManagement: ModelManagementController
    private val pickerTickets = ModelPickerTickets()
    private var recordingObserver: WaveInput.Observer? = null
    private var observationSettings: ObservationSettings? = null
    private var liveSettings: ObservationSettings? = null
    private var imeLiveSettings: ObservationSettings? = null
    fun liveRecordingStatus(): String = liveSettings?.current?.message ?: "实时分段（主 App）：关闭"
    fun saveLiveRecording(enabled: Boolean): Boolean = saveRecordingChoice(liveSettings, enabled)
    fun imeLiveRecordingStatus(): String = imeLiveSettings?.current?.message ?: "实时预览（输入法）：关闭"
    fun saveImeLiveRecording(enabled: Boolean): Boolean = saveRecordingChoice(imeLiveSettings, enabled)
    fun imeLiveRecordingEnabled(): Boolean = imeLiveSettings?.current?.enabled == true
    fun startAppRecording(language: String?, permission: java.util.function.BooleanSupplier): Boolean =
        if (liveSettings?.current?.enabled == true) asrOperation!!.startLiveRecording(language, permission, liveSession)
        else startObservedRecording(language)
    fun cancelLiveRecording() { asrOperation?.cancelLiveRecording() }
    /** Null is the immutable OFF choice for this recording; never reread during capture. */
    fun recordingObserver(): WaveInput.Observer? = if (observationSettings?.current?.enabled == true) recordingObserver else null
    fun observationStatus(): String = observationSettings?.current?.message ?: "离线语音观察：关闭"
    fun startObservedRecording(language: String?): Boolean = asrOperation!!.startRecording(language) { recordingObserver() }
    fun saveObservation(enabled: Boolean): Boolean = saveRecordingChoice(observationSettings, enabled)
    private fun saveRecordingChoice(settings: ObservationSettings?, enabled: Boolean): Boolean = try {
        settings != null && coordinator!!.submit { settings.save(enabled); appState!!.notifyChange() }
    } catch (rejected: java.util.concurrent.RejectedExecutionException) { false }

    private class ObservationSettings(private val app: Context, private val name: String = "recording-observation",
        private val label: String = "离线语音观察") {
        class Selection(val enabled: Boolean, val message: String)
        private fun prefs() = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        private fun normal(enabled: Boolean) = Selection(enabled, "$label：" + if (enabled) "开启" else "关闭")
        @Volatile var current = try {
            when (prefs().getString("silero", null)) {
                null, "off" -> normal(false)
                "on" -> normal(true)
                else -> unreadable()
            }
        } catch (failure: RuntimeException) { unreadable() }
            private set
        private fun unreadable() = Selection(false, "${label}设置读取失败或无效；本进程已关闭，未改写存储。")
        // Same shared worker admits recording and settings writes. A failed
        // commit can dirty the preferences cache; never reread it in-process.
        fun save(enabled: Boolean) {
            val saved = try { prefs().edit().putString("silero", if (enabled) "on" else "off").commit() }
                        catch (failure: RuntimeException) { false }
            current = if (saved) Selection(enabled, normal(enabled).message + "（已保存，下次录音生效）")
                      else Selection(false, "${label}保存未确认；本进程已关闭。请重新选择开启或关闭，重启后以磁盘为准。")
        }
    }
    // Lazy supplier: constructing the graph performs no history filesystem access.
    private var imeHistoryDirectory: (() -> java.io.File)? = null
    private var imeHistory = org.llmasr.minimal.ime.ImeHistoryStore(
        java.util.function.Supplier { (imeHistoryDirectory ?: throw IOException("历史存储尚未初始化")).invoke() },
        HistoryFiles())
    /** Public Android OS contract, not optional java.nio unix views/fileKey. Same v1 bytes and directory. */
    private class HistoryFiles : org.llmasr.minimal.ime.ImeHistoryStore.FileAccess {
        override fun exists(path: java.nio.file.Path): Boolean {
            try { android.system.Os.lstat(path.toString()); return true }
            catch (failure: android.system.ErrnoException) {
                if (failure.errno == android.system.OsConstants.ENOENT) return false
                throw IOException("无法检查文字历史路径", failure)
            }
        }
        override fun identity(path: java.nio.file.Path): String {
            try {
                val s = android.system.Os.lstat(path.toString())
                if (!android.system.OsConstants.S_ISREG(s.st_mode) || s.st_nlink != 1L || s.st_size > 2 * 1024 * 1024)
                    throw IOException("文字历史文件身份无效")
                return "${s.st_dev}:${s.st_ino}:${s.st_mode}:${s.st_nlink}:${s.st_size}:${s.st_mtim.tv_sec}:${s.st_mtim.tv_nsec}:${s.st_ctim.tv_sec}:${s.st_ctim.tv_nsec}"
            } catch (failure: android.system.ErrnoException) { throw IOException("无法检查文字历史文件", failure) }
        }
        override fun replace(temporary: java.nio.file.Path, target: java.nio.file.Path) {
            if (temporary.parent != target.parent) throw IOException("文字历史路径无效")
            try { android.system.Os.rename(temporary.toString(), target.toString()) }
            catch (failure: android.system.ErrnoException) { throw IOException("无法保存文字历史", failure) }
        }
    }
    private val logExports: LogExportController<android.net.Uri>
    init {
        logExports = LogExportController { target -> context!!.contentResolver()!!.openOutputStream(unchanged<android.net.Uri>(target), "wt") }
        modelManagement = ModelManagementController(coordinator, modelRepository, readiness, modelControl, modelState, runtimeLogStore)
        if (catalog != null) modelManagement.bindCatalog(catalog)
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun readiness(): ModelReadiness? = readiness
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun modelAccess(): ModelAccess? = modelAccess
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun modelManagement(): ModelManagementController = modelManagement
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun pickerTickets(): ModelPickerTickets = pickerTickets
    // Suppliers run only after worker admission, preserving synthetic no-ZIP Graph fixtures and UI no-IO.
    fun modelZipSource(uri: android.net.Uri): ModelSource = SafModelZipSource(context!!.contentResolver(), uri,
        java.util.function.Supplier { context.filesDir()!! },
        java.util.function.Supplier { FixedModelPackage.mnn(modelRepository!!.manifest()) })
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun context(): OperationContext? = context
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun coordinator(): TaskCoordinator? = coordinator
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun modelRepository(): ModelRepository? = modelRepository
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun appState(): AppState? = appState
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun textExport(): TextExportController<android.net.Uri>? = textExport
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun asrOperation(): AsrOperation? = asrOperation
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun imeBackend(): ImeController.Backend = imeBackend
    fun imeHistory(): org.llmasr.minimal.ime.ImeHistoryStore = imeHistory
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun logExports(): LogExportController<android.net.Uri> = logExports
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun runtimeLogStore(): RuntimeLogStore? = runtimeLogStore
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun runtimeLogWorker(): RuntimeLogWorker? = runtimeLogWorker
    companion object {
        /** Same safety boundary used by production JNI calls; no test-only bypass. */
        internal fun <T> checkedEngineCall(loaded: Boolean, safety: () -> Boolean, poison: () -> Unit, call: () -> T): T {
            try { return call() }
            finally {
                if (loaded) {
                    val unsafe = try { safety() } catch (failure: Throwable) { true }
                    if (unsafe) { poison(); throw IOException(TaskCoordinator.RESTART_REQUIRED) }
                }
            }
        }
        // Preserve Java null forwarding across SDK annotations; scoped bytecode/receiver regression evidence.
        @Suppress("UNCHECKED_CAST") private fun <T> unchanged(value: Any?): T = value as T
        @Volatile private var INSTANCE: AppGraph? = null
        @JvmStatic @Suppress("NON_FINAL_MEMBER_IN_OBJECT")
        open fun get(): AppGraph {
            val g = INSTANCE
            if (g == null) throw IllegalStateException("AppGraph not installed")
            return g
        }
        @JvmStatic @Throws(IOException::class) @Suppress("NON_FINAL_MEMBER_IN_OBJECT")
        open fun install(appContext: Context?) {
            if (appContext == null) throw IllegalArgumentException("appContext required")
            if (INSTANCE != null) return
            synchronized(AppGraph::class.java) {
                if (INSTANCE != null) return
                val opCtx: OperationContext = OperationContext.Android(appContext)
                val manifest = parseManifest(opCtx)
                val readiness = ModelReadiness()
                val state = AppState()
                val coordinator = TaskCoordinator()
                val textExport = TextExportController<android.net.Uri> { target -> opCtx.contentResolver()!!.openOutputStream(unchanged<android.net.Uri>(target), "wt") }
                val space = ModelRepository.SpaceProvider { opCtx.filesDir()!!.usableSpace }
                val app = appContext.applicationContext
                val logStore = RuntimeLogStore()
                val bridge = JniNativeTranscription()
                var nativeLibraryLoaded = false // accessed only by the shared worker
                lateinit var resident: ModelResidency
                fun <T> nativeCall(call: () -> T): T = checkedEngineCall(nativeLibraryLoaded, bridge::enginePoisoned,
                    { resident.poison(); coordinator.poison() }, call)
                resident = ModelResidency(object : ModelResidency.Native {
                    override fun prepare(config: String, cache: String): Double = prepare(config, cache, InferenceBackend.CPU)
                    override fun prepare(config: String, cache: String, backend: InferenceBackend): Double {
                        System.loadLibrary("qwen_asr_jni")
                        nativeLibraryLoaded = true
                        val phases = LoggingInferencePhaseListener.prepareListener(logStore)
                        try { return nativeCall { bridge.prepare(config, cache, backend, phases) }.also { phases.finished(true) } }
                        catch (failure: Throwable) { phases.finished(false); throw failure }
                    }
                    override fun release() { if (nativeLibraryLoaded) nativeCall { bridge.release() } }
                }, { Thread.currentThread().name == "asr-task-worker" })
                val catalog = ModelCatalog(FixedModelPackage.mnn(manifest), opCtx.filesDir()!!, opCtx.cacheDir()!!, space, resident,
                    AndroidModelVerificationIo.Catalog { app.noBackupFilesDir }, readiness)
                val repository = catalog.legacy().repository
                val access = ModelAccess.forCatalog(catalog, resident)
                access.bindSettings(InferenceBackend.Settings(object : InferenceBackend.Store {
                    override fun read(): String? = app.getSharedPreferences("inference-backend", Context.MODE_PRIVATE).getString("backend", null)
                    override fun commit(value: String): Boolean = app.getSharedPreferences("inference-backend", Context.MODE_PRIVATE).edit().putString("backend", value).commit()
                }))
                val logPersistence = RuntimeLogPersistence(opCtx.filesDir())
                val logFailure = RuntimeLogPersistence.FailureSink { reason -> logStore.append(RuntimeLogEventKind.LOG_PERSISTENCE_FAILED, RuntimeLogSource.SHARED, null, reason) }
                val logWorker = RuntimeLogWorker(logStore, logPersistence, logFailure)
                val checkedBridge = object : NativeTranscription {
                    override fun invokeWithListener(config: String?, wav: String?, language: String?, cache: String?, listener: org.llmasr.minimal.asr.InferencePhaseListener?): ByteArray? {
                        return nativeCall { bridge.invokeWithListener(config, wav, language, cache, listener) }
                    }
                }
                val inference = InferenceAdapter(logStore, access::requireResidentReady, null, checkedBridge, object : InferenceAdapter.Session {
                    override fun enter(): Any = access.enterRequest()
                    override fun finish(token: Any, success: Boolean) { access.finishRequest(token, success) }
                    override fun loadsPerRequest(token: Any): Boolean = access.loadsPerRequest()
                    override fun executionReport(token: Any): InferenceBackend.Report {
                        return nativeCall { InferenceBackend.Report.parse(bridge.executionReport(), access.executionBackend()) }
                    }
                })
                val sileroAsset = JniNativeTranscription.SileroAsset(opCtx::openAsset)
                val liveSession = LiveRecordingSession(access, inference, coordinator) { control, config, cache, backend ->
                    val stream = nativeCall { bridge.openSilero(sileroAsset, control, config, cache, backend) }
                    object : LiveRecordingSession.ScoreStream {
                        override fun score(frame: ShortArray, count: Int): Float = nativeCall { stream.score(frame, count) }
                        override fun close() = stream.close() // Also close after ASR reports poison.
                    }
                }
                val ops = AsrOperation(opCtx, coordinator, repository, state, textExport, inference, AppReportWriter(opCtx), access)
                val imeBackend = ImeBackend(opCtx, repository, inference, access, liveSession)
                val built = AppGraph(opCtx, coordinator, repository, state, textExport, ops, readiness, access, catalog, logStore, logWorker, imeBackend, liveSession)
                built.recordingObserver = WaveInput.Observer { pcm, control ->
                    when (bridge.observeSilero(sileroAsset, pcm, control)) {
                        1 -> WaveInput.Observation.SPEECH
                        2 -> WaveInput.Observation.NO_SPEECH
                        else -> WaveInput.Observation.INDETERMINATE
                    }
                }
                built.observationSettings = ObservationSettings(app)
                // One implementation, separate surface consent: v26 App choices never opt the IME in.
                built.liveSettings = ObservationSettings(app, "app-live-recording", "实时分段（主 App）")
                built.imeLiveSettings = ObservationSettings(app, "ime-live-recording", "实时预览（输入法）")
                built.imeHistoryDirectory = { java.io.File(app.noBackupFilesDir, "ime-private") }
                app.registerComponentCallbacks(object : ComponentCallbacks2 {
                    override fun onConfigurationChanged(configuration: Configuration) {}
                    override fun onLowMemory() { ops.startRelease() }
                    override fun onTrimMemory(level: Int) {
                        // UI_HIDDEN(20) is not memory pressure and must not unload.
                        if (level == 5 || level == 10 || level == 15 || level == 40 || level == 60 || level == 80) ops.startRelease()
                    }
                })
                built.asrOperation!!.startupOnce()
                logStore.append(RuntimeLogEventKind.APP_STARTUP, RuntimeLogSource.SHARED, null, "ok")
                logStore.append(RuntimeLogEventKind.APP_READY, RuntimeLogSource.SHARED, null, "ok")
                INSTANCE = built
            }
        }
        @Throws(IOException::class)
        private fun parseManifest(opCtx: OperationContext): ModelManifest {
            val entries = ArrayList<ModelEntry>()
            val buf = ByteArray(8192)
            try {
                val input = opCtx.openAsset("model-manifest.json")
                var primary: Throwable? = null
                try {
                    val out = java.io.ByteArrayOutputStream()
                    while (true) {
                        val n = input!!.read(buf)
                        if (n == -1) break
                        if (out.size() + n > 1024 * 1024) throw IOException("模型清单过大")
                        out.write(buf, 0, n)
                    }
                    val root = JSONObject(String(out.toByteArray(), StandardCharsets.UTF_8))
                    val arr: JSONArray = root.getJSONArray("files")
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        val name = e.getString("file")
                        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) throw IOException("清单条目包含路径分隔符：" + name)
                        entries.add(ModelEntry(name, e.getLong("bytes"), e.getString("sha256")))
                    }
                } catch (failure: Throwable) { primary = failure; throw failure }
                finally {
                    if (input != null) {
                        if (primary == null) input.close()
                        else try { input.close() } catch (secondary: Throwable) {
                            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                            (primary as java.lang.Throwable).addSuppressed(secondary)
                        }
                    }
                }
            } catch (je: org.json.JSONException) { throw IOException("无法解析模型清单：" + je.message) }
            return ModelManifest(entries)
        }
    }
}
