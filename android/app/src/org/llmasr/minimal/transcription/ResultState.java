package org.llmasr.minimal.transcription;

/** App-only text ownership. Text/revision and export revocation epoch change
 * under this monitor. No IO or observers run under it. Edits use revision;
 * exports freeze text and survive edits/new inference, but NOT explicit clear.
 * Export workers check the epoch and mark write admission under this same
 * monitor immediately before provider open. After admission clear cannot undo
 * the external side effect. */
public final class ResultState {
    public static final class Snapshot {
        public final long revision;
        public final String text;
        private final long clearEpoch;
        private final ResultState owner;
        private Snapshot(ResultState owner, long revision, String text, long epoch) {
            this.owner=owner; this.revision=revision; this.text=text; clearEpoch=epoch;
        }
        public boolean isEmpty() { return text.isEmpty(); }
    }
    /** One live request token; mutable fields are owned by the ResultState monitor. */
    public static final class LiveText {
        private long revision;
        private int next, voiceEnd;
        private boolean hasText, pendingStop;
        private LiveText(long revision) { this.revision=revision; }
    }
    private LiveText liveText;
    private long revision, clearEpoch;
    private String text="";

    public synchronized Snapshot begin() { return new Snapshot(this, revision, text, clearEpoch); }
    public synchronized void setText(String value) { text=value == null ? "" : value; revision++; }
    public synchronized void clear() { text=""; revision++; clearEpoch++; }
    public synchronized long applyEdit(Snapshot expected, String edited) {
        if (expected == null || expected.owner != this) return -1;
        return applyEdit(expected.revision, edited);
    }
    public synchronized long applyEdit(long expectedRevision, String edited) {
        if (expectedRevision != revision) return -1;
        text=edited == null ? "" : edited;
        return ++revision;
    }
    public synchronized LiveText beginLive() { return liveText=new LiveText(revision); }
    private static final int LIVE_LIMIT = 100_000;
    // About one second of original silence at 16 kHz, using VAD voice bounds,
    // not the WAV bounds (which include retained padding). Not semantic punctuation.
    private static final int SENTENCE_PAUSE_SAMPLES = 16_000;

    public synchronized boolean appendLive(LiveText token, int ordinal, int voiceStart, int voiceEnd, String value) {
        if (!ownsLive(token, ordinal)) return false;
        if (value != null && !value.isEmpty()) {
            if (voiceStart < token.voiceEnd || voiceEnd <= voiceStart) return false;
            boolean defer = deferrableStop(value);
            String prefix = joinLive(token, value, voiceStart);
            // Reserve room for the withheld mark as part of this atomic append.
            if (text.length() + (long)prefix.length() + value.length() > LIVE_LIMIT) return false;
            text += prefix + (defer ? value.substring(0, value.length() - 1) : value);
            token.revision = ++revision;
            token.hasText = true;
            token.pendingStop = defer;
            token.voiceEnd = voiceEnd;
        }
        token.next++;
        return true;
    }

    /** Called only after a committed clean capture and successful report; stale edits win. */
    public synchronized void finishLive(LiveText token, int ordinal) {
        if (!ownsLive(token, ordinal)) return;
        if (token.pendingStop) { text += "。"; revision++; }
        liveText = null; // The final mark cannot be applied by another caller.
    }

    private boolean ownsLive(LiveText token, int ordinal) {
        return token != null && token == liveText && token.revision == revision && ordinal == token.next;
    }
    private String joinLive(LiveText token, String value, int voiceStart) {
        if (text.isEmpty()) return "";
        int previous = text.codePointBefore(text.length());
        if (!token.hasText) return previous == '\n' || previous == '\r' ? "" : "\n";
        int first = value.codePointAt(0);
        if (token.pendingStop && voiceStart - token.voiceEnd >= SENTENCE_PAUSE_SAMPLES && !continuationPunctuation(first)) return "。";
        int i = text.length();
        while (i > Character.charCount(previous) && combiningMark(previous)) {
            i -= Character.charCount(previous);
            previous = text.codePointBefore(i);
        }
        return spacedWord(previous) && spacedWord(first) ? " " : "";
    }
    private static boolean continuationPunctuation(int cp) {
        int kind = Character.getType(cp);
        // Keep the segment's explicit leading stop/closing punctuation; do not invent "。？！".
        return kind == Character.OTHER_PUNCTUATION || kind == Character.END_PUNCTUATION || kind == Character.FINAL_QUOTE_PUNCTUATION;
    }
    private static boolean deferrableStop(String value) {
        int last = value.length() - 1;
        if (last < 1 || value.charAt(last) != '。') return false;
        int before = value.codePointBefore(last);
        return Character.isLetterOrDigit(before) || combiningMark(before);
    }
    private static boolean combiningMark(int cp) {
        int kind = Character.getType(cp);
        return kind == Character.NON_SPACING_MARK || kind == Character.COMBINING_SPACING_MARK || kind == Character.ENCLOSING_MARK;
    }
    private static boolean spacedWord(int cp) {
        if (!Character.isLetterOrDigit(cp)) return false;
        switch (Character.UnicodeScript.of(cp)) {
            case HAN: case HIRAGANA: case KATAKANA: case HANGUL: case BOPOMOFO: return false;
            default: return cp < 0xff00 || cp > 0xffef; // Don't insert spaces beside fullwidth forms.
        }
    }
    public synchronized void endLive(LiveText token) { if (token == liveText) liveText=null; }
    /** Called while holding this monitor through the controller's state change.
     * Package-private: a snapshot is not a general external-write capability. */
    synchronized boolean exportValid(Snapshot snapshot) {
        return snapshot != null && snapshot.owner == this && snapshot.clearEpoch == clearEpoch;
    }
    public synchronized boolean live(long value) { return revision == value; }
    public synchronized long currentRevision() { return revision; }
    public synchronized String currentText() { return text; }
}
