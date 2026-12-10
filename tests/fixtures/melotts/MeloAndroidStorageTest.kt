package org.llmasr.minimal.tts

import java.nio.file.Files
import java.nio.file.Paths
import java.security.Permission
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic Android getFileStore denial on a real JVM store/import path, not an Android runner. */
@Suppress("DEPRECATION", "removal")
object MeloAndroidStorageTest {
    @JvmStatic fun main(args: Array<String>) {
        val pack = Paths.get(args[0])
        val root = Paths.get(args[1])
        val opens = AtomicInteger()
        val denied = AtomicInteger()
        val previous = System.getSecurityManager()
        try {
            System.setSecurityManager(object : SecurityManager() {
                override fun checkPermission(permission: Permission) {
                    if (permission.name == "getFileStoreAttributes") {
                        denied.incrementAndGet()
                        throw SecurityException("synthetic Android getFileStore denial")
                    }
                }
            })
            val controller = MeloImport(MeloModelStore(root), Runnable::run, {})
            check(controller.install({ opens.incrementAndGet(); Files.newInputStream(pack) }, { true }, { true }), "import must be admitted")
            check(controller.present() && opens.get() == 1, "Android-compatible space preflight must reach one provider open and install")
            check(controller.message() == "MeloTTS 模型已安装。" && !controller.busy(), "successful import must visibly finish")
            check(denied.get() == 0, "installer must not call unsupported Android getFileStore")
            println("PASS synthetic Android file-store denial: one provider read, verified publication, visible terminal success")
        } finally { System.setSecurityManager(previous) }
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
