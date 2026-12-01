package org.llmasr.minimal.transcription;

/** One recording's text. Callers serialize access and separately own editor/session authority. */
public final class LiveParagraph {
    static final int LIMIT = 100_000;
    // About one second of original silence at 16 kHz, using VAD voice bounds,
    // not the WAV bounds (which include retained padding). Not semantic punctuation.
    private static final int SENTENCE_PAUSE_SAMPLES = 16_000;
    private final StringBuilder text = new StringBuilder();
    private final int limit;
    private int next, voiceEnd;
    private boolean pendingStop, finished;

    public LiveParagraph() { this(LIMIT); }
    LiveParagraph(int limit) { this.limit = limit; }

    /** New suffix, empty for an empty segment, null on rejected order/bounds/size. */
    public String append(int ordinal, int voiceStart, int voiceEnd, String value) {
        if (finished || ordinal != next) return null;
        if (value == null || value.isEmpty()) { next++; return ""; }
        if (voiceStart < this.voiceEnd || voiceEnd <= voiceStart) return null;
        boolean defer = deferrableStop(value);
        String prefix = join(value, voiceStart);
        // Reserve room for the withheld mark as part of this append.
        if (text.length() + (long)prefix.length() + value.length() > limit) return null;
        String suffix = prefix + (defer ? value.substring(0, value.length() - 1) : value);
        text.append(suffix);
        this.voiceEnd = voiceEnd;
        pendingStop = defer;
        next++;
        return suffix;
    }

    /** Adds and returns the final suffix at most once, or null for stale ordering. */
    public String finish(int ordinal) {
        if (finished || ordinal != next) return null;
        finished = true;
        if (!pendingStop) return "";
        text.append('。');
        return "。";
    }

    public String snapshot() { return text.toString(); }

    private String join(String value, int voiceStart) {
        if (text.length() == 0) return "";
        int first = value.codePointAt(0);
        if (pendingStop && voiceStart - voiceEnd >= SENTENCE_PAUSE_SAMPLES && !continuationPunctuation(first)) return "。";
        int i = text.length(), previous = text.codePointBefore(i);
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
}
