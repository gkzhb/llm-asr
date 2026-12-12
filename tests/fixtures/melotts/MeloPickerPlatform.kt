package android.content

import android.net.Uri

/** Bounded host shape of the public ClipData API; no provider or Android grant emulation. */
class ClipData(@Suppress("UNUSED_PARAMETER") label: CharSequence?,
               @Suppress("UNUSED_PARAMETER") mimeTypes: Array<String>, item: Item) {
    constructor(count: Int) : this(null, emptyArray(), Item("synthetic")) {
        items.clear(); repeat(count) { items.add(Item("synthetic")) }
    }
    private val items = arrayListOf(item)
    var emptyForTest = false
    var failForTest = false
    val itemCount: Int get() {
        if (failForTest) throw IllegalArgumentException("synthetic provider secret path")
        return if (emptyForTest) 0 else items.size
    }
    fun getItemAt(index: Int): Item = items[index]
    fun addItem(item: Item) { items.add(item) }
    class Item {
        val uri: Uri?
        val text: CharSequence?
        val intent: Intent?
        val htmlText: String? = null
        constructor(uri: Uri) { this.uri = uri; text = null; intent = null }
        constructor(text: CharSequence) { uri = null; this.text = text; intent = null }
        constructor(intent: Intent) { uri = null; text = null; this.intent = intent }
    }
    companion object {
        @JvmStatic fun newPlainText(label: String, text: CharSequence) = ClipData(label, arrayOf("text/plain"), Item(text))
        @JvmStatic fun newRawUri(label: String, uri: Uri) = ClipData(label, arrayOf("text/uri-list"), Item(uri))
    }
}
