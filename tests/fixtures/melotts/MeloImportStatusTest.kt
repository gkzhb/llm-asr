package org.llmasr.minimal.tts

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.ArrayDeque
import java.util.concurrent.Executor

/** Real queued import/store statuses; fixed enums never disclose exception text. */
object MeloImportStatusTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(task: Runnable) { tasks.add(task) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }
    @JvmStatic fun main(args: Array<String>) {
        val root = Paths.get(args[0])
        val cases = listOf("space", "zero", "unsupported", "security", "provider", "read", "close", "null", "package")
        for (mode in cases) {
            val dir = Files.createDirectory(root.resolve(mode))
            val queue = Queue()
            var changes = 0
            var opens = 0
            var probes = 0
            val store = MeloModelStore(dir) {
                probes++
                when (mode) {
                    "space" -> 1L
                    "zero" -> 0L
                    "unsupported" -> throw UnsupportedOperationException("secret URI/path")
                    "security" -> throw SecurityException("secret URI/path")
                    else -> Long.MAX_VALUE
                }
            }
            val controller = MeloImport(store, queue, { changes++ })
            queue.drain()
            check(controller.install({
                opens++
                when (mode) {
                    "provider" -> throw IOException("private exception path or URI")
                    "read" -> object : ByteArrayInputStream(byteArrayOf(0)) {
                        override fun read(): Int = throw UnsupportedOperationException("secret provider URI")
                    }
                    "close" -> object : ByteArrayInputStream(byteArrayOf(0)) {
                        override fun close() { throw IOException("secret provider path") }
                    }
                    "null" -> null
                    else -> ByteArrayInputStream(byteArrayOf(0))
                }
            }, { true }, { true }), "admission failed")
            check(controller.busy() && controller.message() == "正在校验并安装 MeloTTS 模型…" && changes == 2,
                "installation start must publish visible busy status before worker")
            queue.drain()
            val expected = when (mode) {
                "space", "zero" -> MeloModelStore.FailureKind.SPACE.status
                "provider", "read", "null" -> MeloModelStore.FailureKind.PROVIDER.status
                // Invalid bytes stay the primary package failure even when close also fails.
                "close" -> MeloModelStore.FailureKind.PACKAGE.status
                "package" -> MeloModelStore.FailureKind.PACKAGE.status
                else -> "MeloTTS 未安装：请检查存储和所选模型包。"
            }
            check(controller.message() == expected && !controller.busy() && !controller.present() && changes == 3,
                "fixed terminal status/notification failed: $mode")
            check(probes == 1 && opens == if (mode in setOf("space", "zero", "unsupported", "security")) 0 else 1,
                "space failure must precede provider open and never bypass preflight")
            Files.list(dir).use { check(!it.findAny().isPresent, "failed installation left staging") }
        }
        for (mode in listOf("stage-file", "stage-link", "base-file")) localStorage(root, mode)
        println("PASS Melo import queued start, fixed failure stages, no exception disclosure, no bypass or repeat open")
    }
    private fun localStorage(root: java.nio.file.Path, mode: String) {
        val dir = root.resolve(mode)
        val marker = byteArrayOf(7, 3)
        val outside = Files.createDirectory(root.resolve("$mode-outside"))
        val untouched = Files.write(outside.resolve("marker"), marker)
        if (mode == "base-file") Files.write(dir, marker) else Files.createDirectory(dir)
        val stage = dir.resolve(".melo-stage-v1")
        if (mode == "stage-file") Files.write(stage, marker)
        if (mode == "stage-link") Files.createSymbolicLink(stage, outside)
        val queue = Queue()
        var changes = 0
        var opens = 0
        val controller = MeloImport(MeloModelStore(dir), queue, { changes++ })
        queue.drain()
        check(controller.install({ opens++; ByteArrayInputStream(byteArrayOf(0)) }, { true }, { true }),
            "local storage failure must still have visible start")
        check(controller.busy() && changes == 2, "local storage attempt lost start notification")
        queue.drain()
        check(controller.message() == "无法访问 MeloTTS 私有存储；请检查存储状态后重试。" && opens == 0 &&
            !controller.busy() && !controller.present() && changes == 3,
            "local staging/path must report fixed storage failure before provider: $mode")
        check(Files.readAllBytes(untouched).contentEquals(marker), "unsafe staging followed external target")
        when (mode) {
            "stage-link" -> check(Files.isSymbolicLink(stage), "unsafe staging link was changed")
            "stage-file" -> check(Files.readAllBytes(stage).contentEquals(marker), "unsafe staging file was changed")
            "base-file" -> check(Files.readAllBytes(dir).contentEquals(marker), "invalid private base was changed")
        }
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
