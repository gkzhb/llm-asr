@file:Suppress("UNUSED_PARAMETER")
package android.os

class PowerManager { var afterRead: (() -> Unit)? = null; var interactive = true; val isInteractive: Boolean get() { val result = interactive; val hook = afterRead; afterRead = null; hook?.invoke(); return result } }
class Looper { companion object { @JvmStatic fun getMainLooper() = Looper() } }
class Handler(looper: Looper)
