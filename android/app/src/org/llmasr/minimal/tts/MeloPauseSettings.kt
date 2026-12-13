package org.llmasr.minimal.tts

/** Only a numeric preference is persisted; never text, PCM, or request metadata. */
class MeloPauseSettings(private val store: Store) {
    interface Store {
        fun read(): Int?
        fun commit(milliseconds: Int): Boolean
    }
    fun milliseconds(): Int = try { store.read()?.takeIf(::valid) ?: DEFAULT } catch (_: RuntimeException) { DEFAULT }
    fun set(milliseconds: Int): Boolean = valid(milliseconds) && try { store.commit(milliseconds) } catch (_: RuntimeException) { false }
    fun reset(): Boolean = set(DEFAULT)
    companion object {
        const val DEFAULT = 100
        fun valid(milliseconds: Int): Boolean = milliseconds in 0..200 && milliseconds % 25 == 0
        fun frames(milliseconds: Int, halves: Int): Int {
            require(valid(milliseconds) && halves in 0..8)
            return ((milliseconds.toLong() * halves * 44100 + 1000) / 2000).toInt()
        }
    }
}
