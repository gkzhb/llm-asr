package org.llmasr.minimal.model

import java.io.IOException
import java.util.concurrent.CancellationException

/** Shared worker admission; only explicit prepareForCapture may restore/hash/load. */
class ModelAccess @JvmOverloads constructor(private val repository: ModelRepository?, private val readiness: ModelReadiness?,
    private val residency: ModelResidency? = null, private val domain: String = "") {
    private var catalog: ModelCatalog? = null
    private var pinned: Binding? = null
    private var settings: InferenceBackend.Settings? = null
    fun bindSettings(value: InferenceBackend.Settings) { settings = value }
    fun backendSelection(): InferenceBackend.Selection = settings?.snapshot() ?: InferenceBackend.Selection(InferenceBackend.CPU, 0)
    private fun executionSelection(): InferenceBackend.Selection = pinned?.selection ?: backendSelection()
    fun executionBackend(): InferenceBackend { settings?.requireConfirmed(); return executionSelection().backend }
    fun settingsStatus(): String = if (settings?.snapshot()?.persistenceUncertain == true) InferenceBackend.PERSISTENCE_UNCERTAIN else ""
    fun loadBackendSettings() { settings?.load() }
    fun changeBackend(next: InferenceBackend): Boolean = (settings ?: throw IOException("推理设置未初始化")).change(next) {
        requestRelease(); release()
    }
    fun poison() { residency?.poison() }
    fun loadsPerRequest(): Boolean = false // Both supported backends retain their loaded graph.
    private constructor(catalog: ModelCatalog, residency: ModelResidency) : this(null, null, residency) { this.catalog = catalog }
    companion object {
        @JvmStatic fun forCatalog(catalog: ModelCatalog, residency: ModelResidency): ModelAccess = ModelAccess(catalog, residency)
    }
    class Binding internal constructor(@JvmField val deployment: ModelDeployment, @JvmField val selection: InferenceBackend.Selection)
    /** Shared-worker request binding. No selection reread after binding until actual cleanup. */
    @Throws(IOException::class)
    fun pin(): Binding? {
        settings?.requireConfirmed()
        val models = catalog ?: return null
        if (pinned != null) throw IOException("模型请求已绑定")
        return Binding(models.selected(), backendSelection()).also { pinned = it }
    }
    @Throws(IOException::class)
    fun unpin(binding: Binding?) {
        if (binding == null) return
        if (pinned !== binding) throw IOException("模型请求绑定失效")
        pinned = null
        catalog?.publishReadiness()
    }
    private fun target(): ModelAccess? = catalog?.let { (pinned?.deployment ?: it.selected()).access }
    @Throws(IOException::class)
    fun configPath(fallback: String): String = if (catalog == null) fallback else
        (pinned?.deployment ?: throw IOException("模型请求尚未绑定")).configPath()
    @Throws(IOException::class)
    fun cachePath(fallback: String): String = if (catalog == null) fallback else
        effectiveCache(pinned ?: throw IOException("模型请求尚未绑定")).absolutePath
    private fun effectiveCache(binding: Binding): java.io.File {
        if (binding.selection.backend == InferenceBackend.CPU) return binding.deployment.cache
        val base = (catalog ?: throw IOException("模型管理尚未初始化")).prepareCache(binding.deployment)
        val dir = java.io.File(base, "opencl-v1")
        if (java.nio.file.Files.isSymbolicLink(dir.toPath()) || dir.absoluteFile != dir.canonicalFile || dir.canonicalFile.parentFile != base ||
            (!dir.isDirectory && !dir.mkdir())) throw IOException("推理缓存目录无效")
        return dir
    }
    private fun executionGeneration(): String = executionIdentity(readyGeneration())
    private fun executionIdentity(g: String): String {
        if (catalog == null) return g // legacy CPU callers keep the original identity
        val s = executionSelection()
        return g + ":backend=" + s.backend.id + ":revision=" + s.revision
    }
    @Throws(IOException::class)
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun requireReady() {
        target()?.let { it.requireReady(); return }
        val repo = repository ?: throw IOException("模型管理尚未初始化")
        val proof = repo.verification() ?: throw IOException("模型未准备，请到模型管理完整校验")
        proof.requireReady(repo)
    }
    @Throws(IOException::class)
    fun readyGeneration(): String {
        target()?.let { return it.readyGeneration() }
        val repo = repository ?: throw IOException("模型管理尚未初始化")
        return domain + (repo.verification() ?: throw IOException("缺少持久模型证明")).readyGeneration(repo)
    }
    @Throws(IOException::class)
    fun requireResidentReady() {
        settings?.requireConfirmed()
        val resident = residency ?: throw IOException("模型内存管理未绑定")
        resident.requireReady(executionGeneration())
    }
    /** Capture startup later rechecks this exact worker-qualified generation, without file IO. */
    fun requireLiveResidentReady(): String {
        val requested = executionBackend()
        val generation = readyGeneration()
        val resident = residency ?: throw IOException("模型内存管理未绑定")
        resident.requireReady(executionIdentity(generation), requested)
        return generation
    }
    @Throws(Exception::class)
    fun prepare(config: String, cache: String): Double {
        settings?.requireConfirmed()
        catalog?.let { models ->
            val binding = pinned ?: throw IOException("模型请求尚未绑定")
            if (binding.selection.backend == InferenceBackend.CPU) models.prepareCache(binding.deployment)
            val dir = effectiveCache(binding)
            val resident = residency ?: throw IOException("模型内存管理未绑定")
            val g = executionGeneration()
            return resident.prepare(g, configPath(config), dir.absolutePath, binding.selection.backend) {
                if (executionGeneration() != g || (settings != null && settings!!.snapshot() != binding.selection)) throw IOException("推理设置或模型世代已变化")
            }
        }
        val resident = residency ?: throw IOException("模型内存管理未绑定")
        val g = readyGeneration()
        return resident.prepare(g, config, cache, executionBackend()) { if (readyGeneration() != g) throw IOException("模型世代已变化") }
    }
    /** Feature-supplied arbitration; model core never imports audio or presentation packages. */
    interface PreparationControl {
        fun cancelled(): Boolean
        fun reserve(ready: ModelReadiness, token: ModelReadiness.VerifyToken): Boolean
        fun succeed(ready: ModelReadiness, token: ModelReadiness.VerifyToken): Boolean
    }
    /** Existing App callers keep proof-before-native preparation. */
    @Throws(Exception::class)
    fun prepareForCapture(control: PreparationControl, config: String, cache: String, progress: (String) -> Unit) {
        qualifyCapture(control, progress)
        loadForCapture(control, config, cache, progress)
    }
    /** Worker-only file qualification; deliberately does not require or load a resident. */
    @Throws(Exception::class)
    fun qualifyCapture(control: PreparationControl, progress: (String) -> Unit) {
        target()?.let { it.qualifyCapture(control, progress); return }
        fun checkpoint() { if (control.cancelled()) throw CancellationException() }
        checkpoint()
        val repo = repository ?: throw IOException("模型管理尚未初始化")
        val proof = repo.verification() ?: throw IOException("缺少模型证明，请到模型管理导入 / 修复")
        val ready = readiness ?: throw IOException("模型状态未绑定")
        val current = try { requireReady(); true } catch (unverified: IOException) { false }
        if (!current) {
            progress("正在恢复模型证明……")
            checkpoint()
            val restored = try { restoreFast() } catch (unverified: IOException) { false }
            checkpoint()
            if (!restored) {
                var token: ModelVerification.Token? = null
                var success = false
                try {
                    checkpoint()
                    progress("正在完整校验模型 SHA-256，可取消……")
                    checkpoint()
                    token = proof.begin(repo)
                    repo.verifyAll(object : ModelRepository.Progress {
                        override fun update(stage: ModelRepository.Stage?, file: String?, index: Int, count: Int,
                            done: Long, total: Long, sd: Long, st: Long, reused: Long) {
                            progress("正在完整校验模型 SHA-256：${index + 1} / $count，$sd / $st 字节")
                        }
                    }, object : ModelRepository.CancelGate {
                        override fun cancelled(): Boolean = control.cancelled()
                        override fun reservePublish(): Boolean = false // Verification never publishes model files.
                    })
                    success = proof.commit(repo, token, object : ModelVerification.CommitGate {
                        override fun reserve(epoch: ModelReadiness.VerifyToken): Boolean = control.reserve(ready, epoch)
                        override fun succeed(epoch: ModelReadiness.VerifyToken): Boolean = control.succeed(ready, epoch)
                    })
                    if (!success) throw CancellationException()
                } catch (cancelled: ModelRepository.CancelledException) {
                    throw CancellationException()
                } catch (failure: ModelRepository.InvalidModelException) {
                    ready.markInvalid()
                    throw failure
                } finally {
                    if (!success && token != null) ready.finishUnverified(token.epoch)
                    ready.notifyChange()
                }
            }
        }
        checkpoint()
    }
    @Throws(Exception::class)
    fun loadForCapture(control: PreparationControl, config: String, cache: String, progress: (String) -> Unit) {
        if (control.cancelled()) throw CancellationException()
        progress(if (executionBackend() == InferenceBackend.OPENCL) "正在加载 / 复用 OpenCL 驻留模型；CPU 音频、算子可能回退 CPU，取消等待实际收尾……" else "正在加载 / 复用 CPU 模型到内存；录音可先停止，取消等待实际收尾……")
        if (control.cancelled()) throw CancellationException()
        prepare(config, cache) // Native stays on the sole shared worker.
        if (control.cancelled()) {
            // Cancellation still evicts GPU preparation, independently of warm-load policy.
            if (executionBackend() == InferenceBackend.OPENCL) { requestRelease(); release() }
            throw CancellationException()
        }
        requireResidentReady()
    }
    fun captureEpoch(): Long = (residency ?: throw IOException("模型内存管理未绑定")).captureEpoch()
    fun startEarlyCapture(epoch: Long, start: () -> Boolean): Boolean {
        settings?.requireConfirmed()
        return (residency ?: throw IOException("模型内存管理未绑定")).startEarlyCapture(epoch, start)
    }
    /** Generation is resolved on worker before dispatch; no filesystem IO at hardware start. */
    @Throws(IOException::class)
    fun startCapture(generation: String, start: () -> Boolean): Boolean {
        settings?.requireConfirmed()
        return (residency ?: throw IOException("模型内存管理未绑定")).startCapture(executionIdentity(generation), start)
    }
    /** The worker keeps its existing inference adapter; only physical failed-request drain is scoped. */
    fun <T> withLiveScorer(action: () -> T): T =
        (residency ?: throw IOException("模型内存管理未绑定")).withLiveScorer(action)
    fun requestRelease() { residency?.requestRelease() }
    @Throws(Exception::class)
    fun release() { residency?.drainRelease() }
    fun finishSelectionSnapshot() { catalog?.publishReadiness() }
    fun residentSnapshot(): ModelResidency.Snapshot? = residency?.snapshot()
    @Throws(IOException::class)
    fun enterRequest(): Any {
        settings?.requireConfirmed()
        return (residency ?: throw IOException("模型内存管理未绑定")).enter(executionGeneration())
    }
    @Throws(Exception::class)
    fun finishRequest(token: Any, success: Boolean) { (residency ?: throw IOException("模型内存管理未绑定")).finish(token, success) }
    /** Startup MAINTENANCE / explicit management worker only; never falls back to SHA. */
    @Throws(IOException::class)
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun restoreFast(): Boolean {
        catalog?.let { it.load(); return it.selected().access.restoreFast().also { _ -> it.publishReadiness() } }
        val repo = repository ?: throw IOException("模型管理尚未初始化")
        val proof = repo.verification() ?: throw IOException("缺少持久模型证明")
        return proof.restoreFast(repo)
    }
}
