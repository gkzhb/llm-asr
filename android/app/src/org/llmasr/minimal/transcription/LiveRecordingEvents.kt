package org.llmasr.minimal.transcription

import org.llmasr.minimal.model.InferenceBackend

/** Presentation seam for one live attempt. Dispatch before entering the supplied short gates.
 * The worker waits for each event, but microphone reads never wait for segment publication. */
interface LiveRecordingEvents {
    data class Segment(val ordinal: Int, val voiceStart: Int, val voiceEnd: Int, val text: String?)
    fun capturing(backend: InferenceBackend)
    fun start(hardware: () -> Boolean): Boolean = hardware()
    fun segment(segment: Segment, publish: (() -> Boolean) -> Unit)
    /** CPU scorer and microphone have actually terminated. Claim the clean outcome at most once. */
    fun complete(segments: Int, claim: () -> Unit)
}
