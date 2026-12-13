package org.llmasr.minimal

import android.content.Context
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.ArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.llmasr.minimal.asr.InferenceAdapter
import org.llmasr.minimal.asr.JniNativeTranscription
import org.llmasr.minimal.asr.LoggingInferencePhaseListener
import org.llmasr.minimal.asr.TranscriptOptions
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
import org.llmasr.minimal.tts.MeloApp
import org.llmasr.minimal.tts.MeloRuntime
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
    private val imeBackend: ImeBackend, private val liveSession: LiveRecordingSession,
    private val transcriptSettings: TranscriptSettings) {
    private val modelState = ModelManagementState()
    private val modelControl = ModelOperationControl()
    private val modelManagement: ModelManagementController
    private val pickerTickets = ModelPickerTickets()
    private var recordingObserver: WaveInput.Observer? = null
    private var meloFactory: (() -> MeloApp)? = null
    private val melo by lazy { meloFactory?.invoke() }
    fun meloReadAloud(): MeloApp? = melo
    enum class RecordingChoice(val label: String, internal val preference: String) {
        OBSERVATION("离线语音观察", "recording-observation"),
        APP_LIVE("实时分段（主 App）", "app-live-recording"),
        IME_LIVE("实时预览（输入法）", "ime-live-recording");

        fun action(enabled: Boolean): String = (if (enabled) "开启" else "关闭") + label
        private fun status(enabled: Boolean) = "$label：" + if (enabled) "开启" else "关闭"
        internal fun confirmed(enabled: Boolean, saved: Boolean = false) = RecordingChoiceState(
            enabled, enabled, status(enabled) + if (saved) "（已保存，下次录音生效）" else "")
    }

    /** Last confirmed/default and effective can differ. A failed intent is not a checked state. */
    @ConsistentCopyVisibility
    data class RecordingChoiceState internal constructor(
        val confirmed: Boolean?, val effective: Boolean, val message: String,
        val pending: Boolean? = null, val retry: Boolean? = null, val persistenceUncertain: Boolean = false
    )

    private lateinit var recordingChoices: Map<RecordingChoice, RecordingSettings>
    fun recordingChoice(choice: RecordingChoice): RecordingChoiceState = recordingChoices.getValue(choice).current
    fun saveRecordingChoice(choice: RecordingChoice, enabled: Boolean): Boolean = submitRecordingChoice(choice, enabled)
    /** Retry only the intent in this rendered snapshot, not the reverse of the effective value. */
    fun retryRecordingChoice(choice: RecordingChoice, expected: RecordingChoiceState): Boolean =
        expected.retry?.let { submitRecordingChoice(choice, it, expected) } ?: false

    fun liveRecordingStatus(): String = recordingChoice(RecordingChoice.APP_LIVE).message
    fun saveLiveRecording(enabled: Boolean): Boolean = saveRecordingChoice(RecordingChoice.APP_LIVE, enabled)
    fun imeLiveRecordingEnabled(): Boolean = recordingChoice(RecordingChoice.IME_LIVE).effective
    fun saveImeLiveRecording(enabled: Boolean): Boolean = saveRecordingChoice(RecordingChoice.IME_LIVE, enabled)
    fun startAppRecording(language: String?, permission: java.util.function.BooleanSupplier): Boolean =
        if (recordingChoice(RecordingChoice.APP_LIVE).effective) asrOperation!!.startLiveRecording(language, permission, liveSession)
        else startObservedRecording(language)
    fun cancelLiveRecording() { asrOperation?.cancelLiveRecording() }
    /** Null is the immutable OFF choice for this recording; never reread during capture. */
    fun recordingObserver(): WaveInput.Observer? = if (recordingChoice(RecordingChoice.OBSERVATION).effective) recordingObserver else null
    fun observationStatus(): String = recordingChoice(RecordingChoice.OBSERVATION).message
    fun startObservedRecording(language: String?): Boolean = asrOperation!!.startRecording(language) { recordingObserver() }
    fun saveObservation(enabled: Boolean): Boolean = saveRecordingChoice(RecordingChoice.OBSERVATION, enabled)

    private fun submitRecordingChoice(choice: RecordingChoice, enabled: Boolean, expected: RecordingChoiceState? = null): Boolean {
        val settings = recordingChoices.getValue(choice)
        val before = settings.current
        if (expected != null && before !== expected) return false
        var attempt: RecordingSettings.Attempt? = null
        return try {
            val admitted = coordinator!!.submit({
                attempt?.let { settings.save(enabled, it.previous); appState!!.notifyChange() }
            }, {
                attempt = settings.begin(enabled, expected)
            }, {
                attempt?.let { if (settings.reject(it.pending, it.previous, enabled)) appState!!.notifyChange() }
            })
            if (!admitted && before.pending == null && settings.reject(before, before, enabled)) appState!!.notifyChange()
            admitted && attempt != null
        } catch (rejected: RejectedExecutionException) { false }
    }

    class TranscriptSettingsState internal constructor(val options: TranscriptOptions, val message: String)
    fun transcriptSettings(): TranscriptSettingsState = transcriptSettings.current

    /** Shared worker orders durable publication and admission on both surfaces. */
    fun saveTranscriptSettings(expected: TranscriptSettingsState, next: TranscriptOptions): Boolean {
        if (transcriptSettings.current !== expected) return false
        var currentAtAdmission = false
        return try {
            val accepted = coordinator!!.submit({
                if (currentAtAdmission) {
                    transcriptSettings.save(next)
                    appState!!.notifyChange()
                }
            }, { currentAtAdmission = transcriptSettings.current === expected })
            accepted && currentAtAdmission
        } catch (rejected: RejectedExecutionException) { false }
    }

    private class TranscriptSettings(private val app: Context) {
        private val directory get() = app.noBackupFilesDir.toPath()
        private val maxBytes = 4096
        @Volatile var current = try { TranscriptSettingsState(load(), "") }
        catch (failure: Exception) { TranscriptSettingsState(TranscriptOptions.OFF, "无法读取设置；本进程使用关闭状态。") }
            private set

        private fun load(): TranscriptOptions {
            val target = directory.resolve("transcript-options-v1")
            if (Files.notExists(target, NOFOLLOW_LINKS)) return TranscriptOptions.OFF
            if (!Files.isRegularFile(target, NOFOLLOW_LINKS)) throw IOException("设置文件无效")
            val bytes = ByteBuffer.allocate(maxBytes + 1)
            FileChannel.open(target, READ, NOFOLLOW_LINKS).use { input ->
                while (bytes.hasRemaining() && input.read(bytes) > 0) { /* bounded local read */ }
            }
            if (!bytes.hasRemaining()) throw IOException("设置文件过大")
            bytes.flip()
            val encoded = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(bytes).toString()
            val fields = encoded.split('\u0000')
            if (fields.size != 5) throw IOException("设置格式无效")
            fun flag(value: String): Boolean = when (value) {
                "0" -> false
                "1" -> true
                else -> throw IOException("设置开关无效")
            }
            return when (fields[0]) {
                // Do not reinterpret any former template as recognition context, even if enabled.
                "v1" -> TranscriptOptions.parse(flag(fields[1]), fields[2], false, "")
                "v2" -> TranscriptOptions.parse(flag(fields[1]), fields[2], flag(fields[3]), fields[4])
                else -> throw IOException("设置版本无效")
            }
        }

        private fun persist(options: TranscriptOptions) {
            fun flag(on: Boolean) = if (on) "1" else "0"
            val encoded = listOf("v2", flag(options.hotwordsEnabled), options.hotwords,
                flag(options.backgroundEnabled), options.background).joinToString("\u0000").toByteArray(StandardCharsets.UTF_8)
            check(encoded.size <= maxBytes) { "设置编码过大" }
            val directory = directory
            val target = directory.resolve("transcript-options-v1")
            val part = Files.createTempFile(directory, ".transcript-options-", ".part")
            try {
                FileChannel.open(part, WRITE, NOFOLLOW_LINKS).use { output ->
                    val buffer = ByteBuffer.wrap(encoded)
                    while (buffer.hasRemaining()) output.write(buffer)
                    output.force(true)
                }
                Files.move(part, target, ATOMIC_MOVE, REPLACE_EXISTING)
                val directoryFd = android.system.Os.open(directory.toString(), android.system.OsConstants.O_RDONLY or
                    android.system.OsConstants.O_NOFOLLOW, 0)
                try {
                    if (!android.system.OsConstants.S_ISDIR(android.system.Os.fstat(directoryFd).st_mode)) throw IOException("设置目录无效")
                    android.system.Os.fsync(directoryFd)
                } finally { android.system.Os.close(directoryFd) }
            } finally { Files.deleteIfExists(part) }
        }

        fun save(options: TranscriptOptions) {
            current = try {
                persist(options)
                TranscriptSettingsState(options, "已保存；下次转写生效。")
            } catch (failure: Exception) {
                TranscriptSettingsState(TranscriptOptions.disabled(current.options),
                    "无法确认保存；本进程两项均已关闭，重启后以磁盘为准。请重试保存。")
            }
        }
    }

    private class RecordingSettings(private val app: Context, private val choice: RecordingChoice) {
        private fun prefs() = app.getSharedPreferences(choice.preference, Context.MODE_PRIVATE)
        private val state = AtomicReference(try {
            when (prefs().getString("silero", null)) {
                null, "off" -> choice.confirmed(false)
                "on" -> choice.confirmed(true)
                else -> unreadable()
            }
        } catch (failure: RuntimeException) { unreadable() })
        val current: RecordingChoiceState get() = state.get()
        private fun unreadable() = RecordingChoiceState(null, false, "${choice.label}设置读取失败或无效；本进程已关闭，未改写存储。")
        private val uncertain = "本进程已关闭；重启后以磁盘为准。"
        class Attempt(val previous: RecordingChoiceState, val pending: RecordingChoiceState)
        fun begin(enabled: Boolean, expected: RecordingChoiceState?): Attempt? {
            while (true) {
                val previous = current
                // Recheck at admission: a concurrently superseded retry cannot write.
                if (expected != null && previous !== expected) return null
                val pending = previous.copy(message = "正在保存：${choice.action(enabled)}。" +
                    if (previous.persistenceUncertain) uncertain else "", pending = enabled, retry = null)
                if (state.compareAndSet(previous, pending)) return Attempt(previous, pending)
            }
        }
        // A concurrent rejection cannot replace a newer pending or terminal state.
        fun reject(expected: RecordingChoiceState, previous: RecordingChoiceState, enabled: Boolean): Boolean =
            state.compareAndSet(expected, previous.copy(message = "未能提交：${choice.action(enabled)}。本次未写入。" +
                if (previous.persistenceUncertain) uncertain else "", retry = enabled))
        // Same shared worker admits recording and settings writes. A failed
        // commit can dirty the preferences cache; never reread it in-process.
        fun save(enabled: Boolean, previous: RecordingChoiceState) {
            val saved = try { prefs().edit().putString("silero", if (enabled) "on" else "off").commit() }
                        catch (failure: RuntimeException) { false }
            state.set(if (saved) choice.confirmed(enabled, saved = true)
                      else RecordingChoiceState(previous.confirmed, false,
                          "${choice.action(enabled)}保存未确认；$uncertain" +
                              if (enabled) "请重试开启。" else "请用下方按钮重试关闭；拨动开关会尝试开启。",
                          retry = enabled, persistenceUncertain = true))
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
                val coordinator = MeloRuntime.get(appContext).tasks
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
                val transcriptSettings = TranscriptSettings(app)
                val transcriptOptions = { transcriptSettings.current.options }
                val logPersistence = RuntimeLogPersistence(opCtx.filesDir())
                val logFailure = RuntimeLogPersistence.FailureSink { reason -> logStore.append(RuntimeLogEventKind.LOG_PERSISTENCE_FAILED, RuntimeLogSource.SHARED, null, reason) }
                val logWorker = RuntimeLogWorker(logStore, logPersistence, logFailure)
                val checkedBridge = object : NativeTranscription {
                    override fun invokeWithListener(config: String?, wav: String?, language: String?, cache: String?, listener: org.llmasr.minimal.asr.InferencePhaseListener?): ByteArray? {
                        return nativeCall { bridge.invokeWithListener(config, wav, language, cache, listener) }
                    }
                    override fun invokeWithContext(config: String?, wav: String?, language: String?, cache: String?, hotwordContext: String,
                        listener: org.llmasr.minimal.asr.InferencePhaseListener?): ByteArray? =
                        nativeCall { bridge.invokeWithContext(config, wav, language, cache, hotwordContext, listener) }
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
                val ops = AsrOperation(opCtx, coordinator, repository, state, textExport, inference, AppReportWriter(opCtx), access, transcriptOptions)
                val imeBackend = ImeBackend(opCtx, repository, inference, access, liveSession, transcriptOptions)
                val built = AppGraph(opCtx, coordinator, repository, state, textExport, ops, readiness, access, catalog, logStore, logWorker, imeBackend, liveSession, transcriptSettings)
                MeloRuntime.get(app).bindRelease { access.requestRelease(); access.release() }
                built.meloFactory = {
                    MeloApp(app, coordinator, { access.requestRelease(); access.release() }) { state.notifyChange() }
                }
                built.recordingObserver = WaveInput.Observer { pcm, control ->
                    when (bridge.observeSilero(sileroAsset, pcm, control)) {
                        1 -> WaveInput.Observation.SPEECH
                        2 -> WaveInput.Observation.NO_SPEECH
                        else -> WaveInput.Observation.INDETERMINATE
                    }
                }
                // One implementation, separate v27 preference files and independent surface consent.
                built.recordingChoices = RecordingChoice.entries.associateWith { RecordingSettings(app, it) }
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
