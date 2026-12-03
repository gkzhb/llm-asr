package org.llmasr.minimal.transcription;

import org.llmasr.minimal.asr.TranscriptOptions;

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
        public final String organized; // Optional candidate of exactly this revision.
        public final boolean originalAvailable;
        private final long clearEpoch;
        private final ResultState owner;
        private Snapshot(ResultState owner, long revision, String text, String organized, boolean originalAvailable, long epoch) {
            this.owner=owner; this.revision=revision; this.text=text; this.organized=organized;
            this.originalAvailable=originalAvailable; clearEpoch=epoch;
        }
        public boolean isEmpty() { return text.isEmpty(); }
    }
    /** One live request token; mutable fields are owned by the ResultState monitor. */
    public static final class LiveText {
        private long revision;
        private boolean appended;
        private final String boundary;
        private final LiveParagraph paragraph;
        private final int previousLength;
        private LiveText(long revision, String text) {
            this.revision=revision;
            previousLength=text.length();
            boundary=text.isEmpty() || text.endsWith("\n") || text.endsWith("\r") ? "" : "\n";
            paragraph=new LiveParagraph(LiveParagraph.LIMIT - text.length() - boundary.length());
        }
    }
    private LiveText liveText;
    private long revision, clearEpoch;
    private String text="";

    private String organized, original;

    public synchronized Snapshot begin() { return new Snapshot(this, revision, text, organized, original!=null, clearEpoch); }
    public synchronized void setText(String value) { setResult(value, null); }
    public void setText(String value, TranscriptOptions options) { setResult(value, value == null ? null : options.format(value)); }
    private synchronized void setResult(String value, String candidate) {
        text=value == null ? "" : value; organized=candidate; original=null; revision++;
    }
    public synchronized void clear() { text=""; organized=null; original=null; revision++; clearEpoch++; }
    public synchronized boolean adoptOrganized(Snapshot expected) {
        if (!ownsResult(expected) || organized==null || organized.equals(text)) return false;
        original=text; text=organized; organized=null; revision++;
        return true;
    }
    public synchronized boolean restoreOriginal(Snapshot expected) {
        if (!ownsResult(expected) || original==null) return false;
        text=original; original=null; organized=null; revision++;
        return true;
    }
    private boolean ownsResult(Snapshot expected) {
        return expected!=null && expected.owner==this && expected.revision==revision;
    }
    public synchronized long applyEdit(Snapshot expected, String edited) {
        if (expected == null || expected.owner != this) return -1;
        return applyEdit(expected.revision, edited);
    }
    public synchronized long applyEdit(long expectedRevision, String edited) {
        if (expectedRevision != revision) return -1;
        text=edited == null ? "" : edited;
        organized=null;
        return ++revision;
    }
    public synchronized LiveText beginLive() { return liveText=new LiveText(revision, text); }

    public synchronized boolean appendLive(LiveText token, int ordinal, int voiceStart, int voiceEnd, String value) {
        if (!ownsLive(token)) return false;
        String suffix=token.paragraph.append(ordinal, voiceStart, voiceEnd, value);
        if (suffix == null) return false;
        if (!suffix.isEmpty()) {
            text += (token.appended ? "" : token.boundary) + suffix;
            token.appended = true; organized=null; original=null;
            token.revision = ++revision;
        }
        return true;
    }

    /** Called only after a committed clean capture and successful report; stale edits win. */
    public synchronized void finishLive(LiveText token, int ordinal) { finishLive(token, ordinal, TranscriptOptions.OFF); }
    public synchronized void finishLive(LiveText token, int ordinal, TranscriptOptions options) {
        if (!ownsLive(token)) return;
        String suffix=token.paragraph.finish(ordinal);
        if (suffix == null) return;
        if (!suffix.isEmpty()) { text += suffix; revision++; }
        if (token.appended && options.getTemplateEnabled()) {
            String draft=options.format(token.paragraph.snapshot());
            if (draft!=null) {
                String candidate=text.substring(0, token.previousLength)+token.boundary+draft;
                if (candidate.length() <= LiveParagraph.LIMIT && !candidate.equals(text)) { organized=candidate; revision++; }
            }
        }
        liveText = null;
    }

    private boolean ownsLive(LiveText token) {
        return token != null && token == liveText && token.revision == revision;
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
