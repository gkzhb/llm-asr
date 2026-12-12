package android.os

/** Model-only saved state fixture; no private URI/text serialization. */
class Bundle {
    private val values = mutableMapOf<String, Any?>()
    fun getString(key: String): String? = values[key] as String?
    fun getInt(key: String, default: Int): Int = values[key] as Int? ?: default
    fun putString(key: String, value: String?) { values[key] = value }
    fun putInt(key: String, value: Int) { values[key] = value }
}
