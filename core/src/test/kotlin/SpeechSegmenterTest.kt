import org.llmasr.minimal.audio.SpeechSegmenter
import org.llmasr.minimal.audio.SpeechSegmenter.Policy

/** Literal boundaries on generated PCM, not model/threshold quality evidence. */
object SpeechSegmenterTest {
    private const val F = SpeechSegmenter.FRAME_SAMPLES
    private val normal = Policy(.75f, .25f, 2, 2, 128, 200, 900, 4096)

    fun run() {
        val scores = listOf(0f, .8f, 0f, .75f, .9f, .5f, .25f, .9f, 0f, 0f, .8f, .9f, .9f)
        val pcm = synthetic(12 * F + 73)
        val whole = observe(pcm, scores, normal, listOf(pcm.size))
        val chopped = observe(pcm, scores, normal, listOf(1, 511, 513, 37, 1600, 2))
        want(whole, pcm, 1408 to 4296, 4992 to 6217)
        want(chopped, pcm, 1408 to 4296, 4992 to 6217)
        for (out in listOf(whole, chopped)) {
            check(out.map { it.voiceStart to it.voiceEnd } == listOf(1536 to 4096, 5120 to 6217))
            check(out[1].voiceStart - out[0].voiceEnd == F * 2) // Includes original silence, not retained padding.
        }

        val continuous = synthetic(7 * F + 9)
        want(observe(continuous, List(8) { .8f }, normal.copy(maxSamples = 1400), listOf(430)),
            continuous, 0 to 1400, 1400 to 2800, 2800 to 3593)
        val exact = synthetic(4 * F)
        want(observe(exact, listOf(1f, 1f, 0f, 0f), normal.copy(maxSamples = 1024, beforeSamples = 0), listOf(F)),
            exact, 0 to 1024)
        // Onsets whose pad would overlap an already emitted tail must start at its exclusive end.
        val close = synthetic(6 * F)
        want(observe(close, listOf(1f, 1f, 0f, 1f, 1f, 0f),
            normal.copy(beforeSamples = 900, afterSamples = 440, endFrames = 1), listOf(1001)),
            close, 0 to 1464, 1464 to 3000)
        val short = synthetic(F + 120)
        want(observe(short, listOf(1f, 1f), normal, listOf(63)), short) // 632 real samples, not 1024
        want(observe(short, listOf(1f, 1f), normal.copy(minSpeechSamples = 600), listOf(63)), short, 0 to 632)
        want(observe(synthetic(17), listOf(1f), normal, listOf(17)), synthetic(17)) // unconfirmed onset
        want(observe(ShortArray(0), emptyList(), normal, listOf(1)), ShortArray(0))
        errorsAndCancellation()
        boundedWrap()
        println("PASS deterministic speech segmentation: 16 kHz PCM, boundaries and terminal errors")
    }

    private fun synthetic(n: Int) = ShortArray(n) { ((it * 379) % 65536 - 32768).toShort() }

    private fun observe(
        pcm: ShortArray, scores: List<Float>, policy: Policy, chunks: List<Int>
    ): List<SpeechSegmenter.Segment> {
        var scored = 0
        val result = mutableListOf<SpeechSegmenter.Segment>()
        val segmenter = SpeechSegmenter(policy, { frame, count ->
            val offset = scored * F
            check(frame.size == F && count == minOf(F, pcm.size - offset)) { "frame must report real sample count" }
            for (i in frame.indices) {
                check(frame[i] == if (i < count) pcm[offset + i] else 0.toShort()) { "frame PCM/context mismatch" }
            }
            scores[scored++]
        }, result::add)
        var at = 0
        var chunk = 0
        while (at < pcm.size) {
            val count = minOf(chunks[chunk++ % chunks.size], pcm.size - at)
            val buffer = pcm.copyOfRange(at, at + count)
            segmenter.append(at, buffer)
            buffer.fill(0) // caller may immediately recycle its ingress array
            at += count
        }
        check(scored == pcm.size / F) { "partial frame must wait for EOF" }
        segmenter.finish(at)
        check(scored == scores.size) { "one score per real hop, no extra drain frame" }
        return result
    }

    private fun want(out: List<SpeechSegmenter.Segment>, pcm: ShortArray, vararg expected: Pair<Int, Int>) {
        val actual = out.map { it.startSample to it.endSample }
        check(actual == expected.toList()) { "segment boundaries $actual != ${expected.toList()}" }
        out.forEachIndexed { index, seg ->
            check(seg.startSample <= seg.voiceStart && seg.voiceStart < seg.voiceEnd && seg.voiceEnd <= seg.endSample)
            check(seg.ordinal == index && seg.pcm.contentEquals(pcm.copyOfRange(seg.startSample, seg.endSample))) {
                "segment order/PCM at $index"
            }
        }
    }

    private inline fun <reified T : Throwable> fails(work: () -> Unit): T {
        try { work() } catch (error: Throwable) {
            check(error is T) { "wrong error $error; expected ${T::class.java.name}" }
            return error
        }
        error("expected ${T::class.java.name}")
    }

    private fun errorsAndCancellation() {
        val chunk = synthetic(F)
        var calls = 0
        var outputs = 0
        fun create(value: Float = 1f) = SpeechSegmenter(normal, { _, _ -> calls++; value }, { outputs++ })
        val cancelled = create()
        cancelled.append(0, chunk)
        cancelled.append(F, chunk, 17)
        cancelled.cancel()
        cancelled.cancel()
        fails<IllegalStateException> { cancelled.finish(F + 17) }
        fails<IllegalStateException> { cancelled.append(F + 17, chunk) }
        check(calls == 1 && outputs == 0)
        val next = create()
        next.append(0, chunk)
        next.append(F, chunk)
        next.finish(2 * F)
        fails<IllegalStateException> { next.finish(2 * F) }
        check(calls == 3 && outputs == 1)
        for (operation in listOf<(SpeechSegmenter) -> Unit>(
            { it.append(F + 1, chunk) }, { it.append(0, chunk) }, { it.append(F, chunk, 0) },
            { it.append(F, chunk, F + 1) }, { it.finish(F + 17) }
        )) {
            val broken = create()
            broken.append(0, chunk)
            fails<IllegalArgumentException> { operation(broken) }
            fails<IllegalStateException> { broken.finish(F) }
        }
        for (score in listOf(Float.NaN, Float.POSITIVE_INFINITY, -.01f, 1.01f)) {
            val broken = create(score)
            fails<IllegalArgumentException> { broken.append(0, chunk) }
            fails<IllegalStateException> { broken.finish(0) }
        }
        val sentinel = IllegalArgumentException("adapter failure")
        val badScore = SpeechSegmenter(normal, { _, _ -> throw sentinel }, { error("unexpected sink") })
        check(fails<IllegalArgumentException> { badScore.append(0, chunk) } === sentinel)
        fails<IllegalStateException> { badScore.append(0, chunk) }
        val sinkFailure = SpeechSegmenter(normal, { _, _ -> 1f }, { throw sentinel })
        sinkFailure.append(0, chunk)
        sinkFailure.append(F, chunk)
        check(fails<IllegalArgumentException> { sinkFailure.finish(2 * F) } === sentinel)
        fails<IllegalStateException> { sinkFailure.finish(2 * F) }
        fails<IllegalArgumentException> { normal.copy(startScore = .25f) }
        fails<IllegalArgumentException> { normal.copy(startFrames = Int.MAX_VALUE) }
        fails<IllegalArgumentException> { normal.copy(afterSamples = -1) }
        fails<IllegalArgumentException> { normal.copy(minSpeechSamples = 4096) }
    }

    private fun boundedWrap() {
        val limit = SpeechSegmenter.LIMIT_SAMPLES
        val max = 1500
        val input = ShortArray(F) { 42 }
        var received = 0
        var covered = 0
        var emitted = 0
        val stream = SpeechSegmenter(normal.copy(maxSamples = max), { _, _ -> 1f }, { segment ->
            check(segment.ordinal == emitted++ && segment.startSample == covered)
            check(segment.pcm.size in 1..max && segment.pcm.all { it == 42.toShort() })
            covered = segment.endSample
        })
        while (received < limit) {
            val n = minOf(F, limit - received)
            stream.append(received, input, n)
            received += n
        }
        stream.finish(received)
        check(covered == 480000 && emitted == 320)
        var scored = 0
        val overflow = SpeechSegmenter(normal, { _, _ -> scored++; 0f }, { error("silence cannot emit") })
        fails<IllegalArgumentException> { overflow.append(0, ShortArray(limit + 1)) }
        check(scored == 0) { "rejected chunk must not be partly consumed" }
        fails<IllegalStateException> { overflow.finish(0) }
    }
}
