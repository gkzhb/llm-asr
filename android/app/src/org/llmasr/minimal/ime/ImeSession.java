package org.llmasr.minimal.ime;

import org.llmasr.minimal.audio.WaveInput;

/** Transient editor state. Mutations are serialized by ImeController; volatile
 * snapshots are read by the main-thread view. No text survives invalidation. */
public final class ImeSession {
    final long token;
    public final String fieldKey;
    volatile boolean valid = true;
    volatile String preview = "";
    volatile String organized;
    volatile WaveInput.Observation observation;
    volatile String status = "点击录音，最长30秒；转写后确认输入。";
    volatile long revision;
    boolean consumed;
    boolean liveAttempt;

    ImeSession(long token, String fieldKey) { this.token = token; this.fieldKey = fieldKey; }
    public String preview() { return preview; }
    public String organized() { return organized; }
    public WaveInput.Observation recordingObservation() { return observation; }
    public String status() { return status; }
    public boolean valid() { return valid; }
    public long revision() { return revision; }
}
