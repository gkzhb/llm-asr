package android.widget

import android.content.Context

/** Records only fixed UI messages in the navigation-only host, not Android toast timing. */
@Suppress("UNUSED_PARAMETER")
class Toast {
    fun show() {}
    companion object {
        const val LENGTH_LONG = 1
        @JvmField val messages = arrayListOf<String>()
        @JvmStatic fun makeText(context: Context?, text: CharSequence?, duration: Int): Toast {
            messages.add(text.toString())
            return Toast()
        }
    }
}
