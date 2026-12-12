package android.text

/** Minimal public TextWatcher/Editable shape; no editor persistence or platform execution claim. */
interface Editable : CharSequence
interface TextWatcher {
    fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int)
    fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int)
    fun afterTextChanged(text: Editable?)
}
