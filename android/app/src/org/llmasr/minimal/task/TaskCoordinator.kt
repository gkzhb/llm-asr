package org.llmasr.minimal.task

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

/** One owner for requests and synchronous snapshots. Invalidations carry no stale busy flag.
 * Admission runs synchronously under ownership before the worker can execute.
 */
class TaskCoordinator(executor: Executor?) {
    fun interface Task { @Throws(Exception::class) fun run() }
    fun interface Listener { fun onChange() }
    private val running = AtomicBoolean()
    private val poisoned = AtomicBoolean()
    @Volatile private var externalPlaybackUncertain = false
    /** Execution can finish while native resource ownership remains quarantined. */
    fun isPoisoned(): Boolean = poisoned.get()
    fun poison() { if (poisoned.compareAndSet(false, true)) notifyChanged() }
    fun poisonExternalPlayback() { externalPlaybackUncertain = true; poison() }
    fun poisonStatus(): String = if (!isPoisoned()) "" else if (externalPlaybackUncertain)
        "系统朗读停止状态未确认；为避免录音与播放重叠，本进程暂停新任务。请完整重启应用后重试。"
        else RESTART_REQUIRED
    private val executor: Executor
    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile private var idle = CountDownLatch(0)

    init {
        if (executor == null) throw IllegalArgumentException("executor required")
        this.executor = executor
    }
    constructor() : this(Executors.newSingleThreadExecutor { r ->
        Thread(r, "asr-task-worker").apply { isDaemon = true }
    })

    fun addListener(listener: Listener?) { if (listener != null) listeners.addIfAbsent(listener) }
    fun removeListener(listener: Listener?) { listeners.remove(listener) }
    fun isBusy(): Boolean = running.get() || poisoned.get()
    @Throws(InterruptedException::class)
    fun awaitFree() {
        if (poisoned.get()) throw IllegalStateException(RESTART_REQUIRED)
        if (!idle.await(5, TimeUnit.SECONDS)) throw IllegalStateException("task did not finish within 5s")
        if (poisoned.get()) throw IllegalStateException(RESTART_REQUIRED)
    }
    fun submit(task: Task?): Boolean = submit(task, Runnable {})
    fun submit(task: Task?, admitted: Runnable?): Boolean = submit(task, admitted, Runnable {})
    /** Roll admitted resources back before releasing ownership on submission failure. */
    fun submit(task: Task?, admitted: Runnable?, abandoned: Runnable?): Boolean = submit(task, admitted, abandoned, Runnable {})
    /** Exact request release acknowledgement, never a global idle snapshot. */
    fun submit(task: Task?, admitted: Runnable?, abandoned: Runnable?, released: Runnable?): Boolean {
        if (task == null || admitted == null || abandoned == null || released == null)
            throw IllegalArgumentException("task/admission/abandon required")
        if (poisoned.get() || !running.compareAndSet(false, true)) return false
        if (poisoned.get()) { running.set(false); return false }
        val completion = CountDownLatch(1)
        idle = completion
        val releaseOnce = AtomicBoolean()
        val finish = Runnable { if (releaseOnce.compareAndSet(false, true)) {
            try { release(completion) } finally { released.run() }
        } }
        try {
            admitted.run()
            notifyChanged()
            executor.execute {
                try { if (poisoned.get()) abandoned.run() else task.run() }
                catch (e: Exception) { throw RuntimeException("Unreported task failure", e) }
                finally { finish.run() }
            }
            return true
        } catch (failure: RuntimeException) {
            try { abandoned.run() } finally { finish.run() }
            throw failure
        } catch (failure: Error) {
            try { abandoned.run() } finally { finish.run() }
            throw failure
        }
    }
    fun <T> withOwnership(work: Supplier<T>?): T {
        if (work == null) throw IllegalArgumentException("work required")
        if (poisoned.get()) throw IllegalStateException(RESTART_REQUIRED)
        if (!running.compareAndSet(false, true)) throw IllegalStateException("已有任务执行中，请等待。")
        if (poisoned.get()) { running.set(false); throw IllegalStateException(RESTART_REQUIRED) }
        val completion = CountDownLatch(1)
        idle = completion
        try { return work.get() }
        finally { release(completion) }
    }
    private fun release(completion: CountDownLatch) {
        running.set(false)
        try { notifyChanged() } finally { completion.countDown() }
    }
    companion object {
        const val RESTART_REQUIRED = "OpenCL 完成状态未确认；本进程推理已禁用，资源未确认释放。请完整重启应用进程后选择 CPU；返回首页或重建界面不能恢复。"
    }
    private fun notifyChanged() {
        for (listener in listeners) {
            try { listener.onChange() }
            catch (fatal: VirtualMachineError) { throw fatal }
            catch (fatal: ThreadDeath) { throw fatal }
            catch (ignored: Throwable) { /* presentation must not retain ownership or skip observers */ }
        }
    }
}
