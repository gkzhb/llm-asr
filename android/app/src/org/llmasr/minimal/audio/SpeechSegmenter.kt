package org.llmasr.minimal.audio

/**
 * One serial owner, one request, mono signed PCM16 at 16 kHz. Offsets count real
 * samples from zero, never time or bytes. Callbacks are synchronous and must not
 * reenter. The capture thread must not call this directly in the live pipeline.
 */
class SpeechSegmenter(private val policy: Policy, private val scorer: Scorer, private val sink: Sink) {
    /** A run starts on consecutive scores >= startScore and ends on consecutive scores <= endScore.
     * The minimum is the real span from onset through the last non-quiet hop (brief gaps count).
     * Padding cannot qualify a run, overlap an earlier segment or exceed the segment cap.
     * Trailing padding fits inside the configured end-confirmation window.
     */
    data class Policy(
        val startScore: Float, val endScore: Float, val startFrames: Int, val endFrames: Int,
        val beforeSamples: Int, val afterSamples: Int, val minSpeechSamples: Int, val maxSamples: Int
    ) {
        init {
            require(endScore in 0f..1f && startScore in 0f..1f && endScore < startScore)
            require(startFrames in 1..MAX_FRAMES && endFrames in 1..MAX_FRAMES)
            require(maxSamples in FRAME_SAMPLES..LIMIT_SAMPLES && minSpeechSamples in 1..maxSamples)
            require(beforeSamples in 0..maxSamples && afterSamples in 0..minOf(maxSamples, endFrames * FRAME_SAMPLES))
            require(beforeSamples + maxOf(minSpeechSamples, startFrames * FRAME_SAMPLES) <= maxSamples)
        }
    }

    /** Borrowed read-only 512-sample window, valid during the call only; tail zeros are not real PCM. */
    fun interface Scorer { fun score(frame: ShortArray, validSamples: Int): Float }
    /** Ownership of pcm transfers to the receiver. endSample is exclusive; no synthetic samples. */
    // Voice bounds are frame estimates, clipped to the cut; retained padding is not voice.
    class Segment internal constructor(val ordinal: Int, val startSample: Int, val endSample: Int,
        val voiceStart: Int, val voiceEnd: Int, val pcm: ShortArray)
    fun interface Sink { fun emit(segment: Segment) }

    private enum class State { OPEN, RUNNING, CLOSED }
    private var state = State.OPEN
    private val frames = Frames()
    private val cuts = Cuts()

    /** Appends a chunk from array index zero; duplicates, gaps, invalid lengths and overflow fail closed. */
    fun append(startSample: Int, pcm: ShortArray, count: Int = pcm.size) = runStep {
        require(startSample == frames.received) { "PCM gap or overlap" }
        require(count in 1..pcm.size && count <= LIMIT_SAMPLES - frames.received) { "Invalid PCM chunk or capture limit exceeded" }
        frames.append(pcm, count)
    }

    /** Manual EOF only, with the capture owner's final count to detect a missing suffix. */
    fun finish(totalSamples: Int) = runStep(close = true) {
        require(totalSamples == frames.received) { "PCM final count mismatch" }
        frames.flush()
        cuts.finish()
    }

    /** Discard pending samples without scoring/emitting. A new request needs a new segmenter AND scorer. */
    fun cancel() {
        check(state != State.RUNNING) { "Segmenter callback must not reenter" }
        close()
    }

    private fun runStep(close: Boolean = false, work: () -> Unit) {
        check(state == State.OPEN) { "Segmenter is not open" }
        state = State.RUNNING
        try {
            work()
            if (close) close() else state = State.OPEN
        } finally {
            // In particular, a score or sink failure cannot turn into a silence frame or replay.
            if (state == State.RUNNING) close()
        }
    }

    private fun close() {
        state = State.CLOSED
        frames.window.fill(0)
        cuts.history.fill(0)
    }

    private inner class Frames {
        val window = ShortArray(FRAME_SAMPLES)
        var received = 0
            private set
        private var fill = 0

        fun append(pcm: ShortArray, count: Int) {
            var consumed = 0
            while (consumed < count) {
                val n = minOf(count - consumed, FRAME_SAMPLES - fill)
                pcm.copyInto(window, fill, consumed, consumed + n)
                consumed += n
                received += n
                fill += n
                if (fill == FRAME_SAMPLES) score()
            }
        }

        fun flush() {
            if (fill == 0) return
            window.fill(0, fill)
            score()
        }

        private fun score() {
            val probability = scorer.score(window, fill)
            require(probability in 0f..1f) { "Invalid frame score" }
            cuts.consume(received - fill, received, window, probability)
            fill = 0
        }
    }

    private inner class Cuts {
        // A live cut can be one hop below max and wait for trailing silence/padding.
        val history = ShortArray(minOf(LIMIT_SAMPLES, policy.maxSamples + FRAME_SAMPLES + policy.endFrames * FRAME_SAMPLES))
        private var written = 0
        private var onRun = 0
        private var onset = 0
        private var cut = 0
        private var voicedEnd = 0
        private var quiet = 0
        private var active = false
        private var lastEnd = 0
        private var ordinal = 0

        fun consume(start: Int, end: Int, frame: ShortArray, score: Float) {
            for (i in start until end) history[i % history.size] = frame[i - start]
            written = end
            if (!active) {
                if (score < policy.startScore) { onRun = 0; return }
                if (onRun++ == 0) onset = start
                if (onRun < policy.startFrames) return
                active = true
                cut = maxOf(lastEnd, onset - policy.beforeSamples)
            }
            if (score > policy.endScore) {
                quiet = 0
                voicedEnd = end
                if (qualified()) {
                    while (voicedEnd - cut >= policy.maxSamples) emit(cut + policy.maxSamples)
                }
            } else if (++quiet >= policy.endFrames) {
                finish()
            }
        }

        private fun qualified(): Boolean = voicedEnd - onset >= policy.minSpeechSamples

        fun finish() {
            // Qualified continuous speech is not dropped just because its final max-split residue is short.
            // Never emit a padding-only residue or let padding alone meet minSpeechSamples.
            if (active && qualified() && voicedEnd > cut) {
                emit(minOf(written, voicedEnd + policy.afterSamples, cut + policy.maxSamples))
            }
            active = false
            onRun = 0
            quiet = 0
        }

        private fun emit(end: Int) {
            check(cut >= maxOf(lastEnd, written - history.size) && cut < end && end <= written) { "Segment PCM was not retained" }
            val pcm = ShortArray(end - cut) { history[(cut + it) % history.size] }
            sink.emit(Segment(ordinal++, cut, end, maxOf(cut, onset), minOf(end, voicedEnd), pcm))
            cut = end
            lastEnd = end
        }
    }

    companion object {
        const val RATE = 16000
        const val FRAME_SAMPLES = 512
        const val LIMIT_SAMPLES = RATE * 30
        private const val MAX_FRAMES = (LIMIT_SAMPLES + FRAME_SAMPLES - 1) / FRAME_SAMPLES
    }
}
