package org.llmasr.minimal.asr

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Local settings; never stringify their values into diagnostic output. */
class TranscriptOptions private constructor(
    val hotwordsEnabled: Boolean, val hotwords: String,
    val backgroundEnabled: Boolean, val background: String,
    private val context: String
) {
    /** One already validated system-context value for the entire request. */
    fun recognitionContext(): String = context

    companion object {
        const val MAX_CONTEXT_BYTES = 1024 // Same bound as the native context port.
        const val MAX_BACKGROUND = 200
        private const val MAX_WORDS = 32
        @JvmField val OFF = TranscriptOptions(false, "", false, "", "")

        @JvmStatic fun disabled(value: TranscriptOptions): TranscriptOptions =
            TranscriptOptions(false, value.hotwords, false, value.background, "")

        @JvmStatic fun parse(wordsOn: Boolean, wordsInput: String, backgroundOn: Boolean, backgroundInput: String): TranscriptOptions {
            require(wordsInput.length <= MAX_CONTEXT_BYTES * 2 && backgroundInput.length <= MAX_BACKGROUND) {
                "热词或识别背景过长。"
            }
            require(wordsInput.codePoints().allMatch { it == 0x0a || it == 0x0d || !blocked(it) }) {
                "热词不能包含尖括号、控制字符或非标准换行。"
            }
            require(backgroundInput.codePoints().noneMatch(::blocked)) {
                "识别背景只能填一行，不能包含尖括号或控制字符。"
            }
            val words = wordsInput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
            require(words.size <= MAX_WORDS && (!wordsOn || words.isNotEmpty())) { "热词限 32 个；开启前至少填写一项。" }
            require(words.all { it.length <= 64 }) { "每个热词限 64 个 UTF-16 字符。" }
            val background = backgroundInput.trim()
            require(!backgroundOn || background.isNotEmpty()) { "开启前请填写一句识别背景。" }
            val wordsContext = words.joinToString(" ")
            require(validUtf8(wordsContext) && validUtf8(background)) { "热词或背景不是有效文本，或超过 UTF-8 字节上限。" }
            val context = listOfNotNull(background.takeIf { backgroundOn }, wordsContext.takeIf { wordsOn }).joinToString(" ")
            require(validUtf8(context)) { "启用的识别背景和热词合计不能超过 1024 个 UTF-8 字节。" }
            return TranscriptOptions(wordsOn, words.joinToString("\n"), backgroundOn, background, context)
        }

        // Same Unicode ranges as native contextControl, independent of device Unicode version.
        private val BLOCKED = arrayOf(
            0x7f..0x9f, 0xad..0xad, 0x600..0x605, 0x61c..0x61c, 0x6dd..0x6dd, 0x70f..0x70f,
            0x890..0x891, 0x8e2..0x8e2, 0x180e..0x180e, 0x200b..0x200f, 0x2028..0x202e,
            0x2060..0x2064, 0x2066..0x206f, 0xfeff..0xfeff, 0xfff9..0xfffb, 0x110bd..0x110bd,
            0x110cd..0x110cd, 0x13430..0x1343f, 0x1bca0..0x1bca3, 0x1d173..0x1d17a,
            0xe0001..0xe0001, 0xe0020..0xe007f
        )
        private fun blocked(cp: Int): Boolean = cp < 0x20 || cp == 0x3c || cp == 0x3e || BLOCKED.any { cp in it }

        private fun validUtf8(text: String): Boolean = try {
            StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text)).remaining() <= MAX_CONTEXT_BYTES
        } catch (ignored: java.nio.charset.CharacterCodingException) { false }
    }
}
