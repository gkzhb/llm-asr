package org.llmasr.minimal.asr

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Private local input. Avoid data-class toString so values are not printed accidentally. */
class TranscriptOptions private constructor(
    val hotwordsEnabled: Boolean, val hotwords: String,
    val templateEnabled: Boolean, val template: String,
    private val context: String, private val slot: String
) {
    fun hotwordContext(): String = if (hotwordsEnabled) context else ""

    /** Draft only: does not mutate a transcript, history, clipboard or host field. */
    fun format(text: String): String? {
        if (!templateEnabled || text.isBlank() || text.length > MAX_RESULT) return null
        val body = when (slot) {
            ORIGINAL -> text
            BULLETS -> SENTENCES.splitToSequence(text).map { it.trim() }.filter { it.isNotEmpty() }
                .joinToString("\n") { "• $it" }
            else -> return null
        }
        val result = template.replace(slot, body)
        return result.takeIf { it.length <= MAX_RESULT && utf8Size(it, MAX_RESULT) }
    }

    companion object {
        const val MAX_WORDS = 32
        const val MAX_CONTEXT_BYTES = 1024
        const val MAX_TEMPLATE = 512
        private const val MAX_RESULT = 32768
        private const val ORIGINAL = "{{原文}}"
        private const val BULLETS = "{{逐句列表}}"
        private val SENTENCES = Regex("(?<=[。！？!?])(?![。！？!?])|[\\r\\n]+|(?<=\\.)[\\t ]+")
        @JvmField val OFF = TranscriptOptions(false, "", false, "", "", "")

        /** Fail closed in this process if storage rejected a change. Keep the previous edit fields. */
        @JvmStatic fun disabled(value: TranscriptOptions): TranscriptOptions =
            TranscriptOptions(false, value.hotwords, false, value.template, value.context, value.slot)

        @JvmStatic fun parse(wordsOn: Boolean, wordsInput: String, templateOn: Boolean, template: String): TranscriptOptions {
            require(wordsInput.length <= MAX_CONTEXT_BYTES * 2 && template.length <= MAX_TEMPLATE) { "热词或整理模板过长。" }
            require(wordsInput.codePoints().allMatch { it == 0x0a || it == 0x0d || !blockedHotwordCodePoint(it) }) {
                "热词不能包含尖括号、控制字符或非标准换行。"
            }
            val words = wordsInput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
            require(words.size <= MAX_WORDS && (!wordsOn || words.isNotEmpty())) { "热词限 32 个；开启前至少填写一项。" }
            require(words.all { it.length <= 64 }) { "每个热词限 64 个 UTF-16 字符。" }
            val context = words.joinToString(" ")
            require(utf8Size(context, MAX_CONTEXT_BYTES)) { "热词不是有效文本，或超过 1024 个 UTF-8 字节。" }
            require(utf8Size(template, MAX_TEMPLATE * 4) && template.none { it.isISOControl() && it != '\r' && it != '\n' && it != '\t' }) { "整理模板不是有效文本。" }
            val slots = listOf(ORIGINAL, BULLETS).filter { it in template }
            val slot = slots.singleOrNull().orEmpty()
            if (templateOn || template.isNotBlank()) {
                require(slot.isNotEmpty() && template.indexOf(slot) == template.lastIndexOf(slot) &&
                    template.replace(slot, "").let { "{{" !in it && "}}" !in it }) {
                    "整理模板必须且只能含有一个 {{原文}} 或 {{逐句列表}}。"
                }
            }
            return TranscriptOptions(wordsOn, words.joinToString("\n"), templateOn, template, context, slot)
        }

        // Mirror the pinned native contextControl table independently of the device's Unicode version.
        // CR and LF are allowed only as word separators, never included in the native context.
        private val BLOCKED = arrayOf(
            0x7f..0x9f, 0xad..0xad, 0x600..0x605, 0x61c..0x61c, 0x6dd..0x6dd, 0x70f..0x70f,
            0x890..0x891, 0x8e2..0x8e2, 0x180e..0x180e, 0x200b..0x200f, 0x2028..0x202e,
            0x2060..0x2064, 0x2066..0x206f, 0xfeff..0xfeff, 0xfff9..0xfffb, 0x110bd..0x110bd,
            0x110cd..0x110cd, 0x13430..0x1343f, 0x1bca0..0x1bca3, 0x1d173..0x1d17a,
            0xe0001..0xe0001, 0xe0020..0xe007f
        )
        private fun blockedHotwordCodePoint(cp: Int): Boolean = cp < 0x20 || cp == 0x3c || cp == 0x3e || BLOCKED.any { cp in it }

        private fun utf8Size(text: String, max: Int): Boolean = try {
            StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text)).remaining() <= max
        } catch (ignored: java.nio.charset.CharacterCodingException) { false }
    }
}
