@file:Suppress("EXTENSION_SHADOWED_BY_MEMBER")
package org.llmasr.minimal

import org.llmasr.minimal.tts.MeloApp
import java.util.WeakHashMap

/** Kotlin-only navigation fake assembly; the legacy Java Graph fake stays unchanged. */
object MeloGraphHost {
    private val instances = WeakHashMap<AppGraph, MeloApp>()
    @JvmStatic fun melo(graph: AppGraph): MeloApp = synchronized(instances) {
        instances.getOrPut(graph) { MeloApp(null, null, null, null) }
    }
}
fun AppGraph.meloReadAloud(): MeloApp? = MeloGraphHost.melo(this)
