@file:Suppress("UNUSED_PARAMETER")
package android.widget

import android.content.Context
import android.text.TextWatcher

/** Edit events are synchronous like the public EditText watcher; no Java fixture rewrite. */
class EditText(context: Context) : TextView(context) {
    private val watchers = mutableListOf<TextWatcher>()
    fun addTextChangedListener(watcher: TextWatcher) { watchers.add(watcher) }
    override fun setText(value: CharSequence) {
        val previous = text
        watchers.toList().forEach { it.beforeTextChanged(previous, 0, previous.length, value.length) }
        super.setText(value)
        watchers.toList().forEach { it.onTextChanged(value, 0, previous.length, value.length) }
        watchers.toList().forEach { it.afterTextChanged(null) }
    }
    fun setMinLines(value: Int) = Unit
    fun setMaxLines(value: Int) = Unit
    fun setHint(value: CharSequence) = Unit
    fun setInputType(value: Int) = Unit
    fun setImeOptions(value: Int) = Unit
    fun setImportantForAutofill(value: Int) = Unit
    fun setFreezesText(value: Boolean) = Unit
    fun setFilters(value: Array<android.text.InputFilter>) = Unit
}
