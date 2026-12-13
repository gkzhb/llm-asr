package org.llmasr.minimal.tts

import org.llmasr.minimal.task.TaskCoordinator
import java.util.function.BooleanSupplier

/** Only assembly is fake; service, worker owner and PCM emission are production Kotlin. */
class MeloRuntime {
    val tasks = TaskCoordinator()
    @Volatile var installed = true
    @Volatile var generate: (ByteArray, BooleanSupplier) -> ShortArray = { _, _ -> shortArrayOf(-32768,-1,0,32767) }
    fun present() = installed
    fun generateProvider(text: ByteArray, cancelled: BooleanSupplier): ShortArray {
        if (!installed) throw java.io.IOException("synthetic missing model")
        return generate.invoke(text, cancelled)
    }
    fun generate(text: ByteArray, cancelled: BooleanSupplier) = generate.invoke(text, cancelled)
    companion object { val instance = MeloRuntime(); fun get(context: Any) = instance }
}
