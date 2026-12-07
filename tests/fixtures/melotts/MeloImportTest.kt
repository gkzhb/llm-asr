package org.llmasr.minimal.tts

import org.llmasr.minimal.task.TaskCoordinator
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Blocking provider ownership witness: synthetic endpoint, fixed public model pack. */
object MeloImportTest {
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
    private class Barrier {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun waitAt() {
            entered.countDown()
            try {
                if (!release.await(6, TimeUnit.SECONDS)) throw IOException("test timed out")
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException(error)
            }
        }
    }
    @JvmStatic fun main(args: Array<String>) {
        val pack = Paths.get(args[0])
        val root = Paths.get(args[1])
        for (mode in arrayOf("open", "read", "close", "publication-environment")) {
            val dir = Files.createDirectory(root.resolve(mode))
            val visible = AtomicBoolean(true)
            val sourceClosed = AtomicBoolean()
            val postCloseChecks = AtomicInteger()
            val io = Executors.newSingleThreadExecutor()
            val ui = Executors.newSingleThreadExecutor()
            val pause = Barrier()
            try {
                val controller = MeloImport(MeloModelStore(dir), io, {})
                val accepted = controller.install({
                    if (mode == "open") pause.waitAt()
                    delayed(pack, mode, pause, sourceClosed)
                }, visible::get, {
                    if (mode == "publication-environment" && sourceClosed.get() && postCloseChecks.incrementAndGet() == 2) {
                        try { pause.waitAt() } catch (error: IOException) { throw AssertionError(error) }
                    }
                    true
                })
                check(accepted && pause.entered.await(5, TimeUnit.SECONDS), "did not reach provider $mode")
                ui.submit {
                    visible.set(false)
                    controller.cancel()
                    visible.set(true) // foreground reentry cannot resurrect attempt
                    check(controller.busy(), "still-active provider owner released early")
                    check(!controller.install({ null }, visible::get, { true }), "overlapping import admitted")
                }.get(2, TimeUnit.SECONDS)
                val tasks = TaskCoordinator(Runnable::run)
                val ran = AtomicBoolean()
                check(tasks.submit({ ran.set(true) }) && ran.get(), "provider must not hold ASR/IME inference owner")
                pause.release.countDown()
                io.submit {}.get(6, TimeUnit.SECONDS)
                check(!controller.busy() && !controller.present(), "cancelled import published or retained owner")
                Files.list(dir).use { check(!it.findAny().isPresent, "staging not reclaimed") }
            } finally {
                pause.release.countDown()
                io.shutdownNow()
                ui.shutdownNow()
                check(io.awaitTermination(7, TimeUnit.SECONDS) && ui.awaitTermination(7, TimeUnit.SECONDS),
                    "provider or caller still live")
            }
        }
        println("MeloTTS provider and publication eligibility stalls isolated; no cancelled publication")
    }
    private fun delayed(pack: Path, mode: String, pause: Barrier, sourceClosed: AtomicBoolean): InputStream =
        object : FilterInputStream(Files.newInputStream(pack)) {
            override fun read(): Int {
                if (mode == "read") pause.waitAt()
                return super.read()
            }
            override fun close() {
                try { if (mode == "close") pause.waitAt() }
                finally { super.close(); sourceClosed.set(true) }
            }
        }
}
