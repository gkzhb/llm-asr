package org.llmasr.minimal.platform;

import java.util.function.LongSupplier;

/** A single bounded process-private handoff. No editor connection, Intent payload or durable state.
 * Android adapters serialize calls on main; synchronization also makes retained host probes deterministic. */
public final class ImeTextEditDraft {
    public static final long LIFETIME_MS = 5 * 60 * 1000L;
    public static final ImeTextEditDraft PROCESS = new ImeTextEditDraft(android.os.SystemClock::elapsedRealtime);
    public interface Save { boolean submit(String text, Result result); }
    public interface Result { void complete(boolean success, String message); }
    private final LongSupplier clock;
    private Ticket current;
    private String pending;
    private Ticket pendingSource;
    private android.os.IBinder editorCapability;
    private java.lang.ref.WeakReference<android.view.View> localEditor;
    private static final String EDITOR_CAPABILITY = "org.llmasr.minimal.local-edit-capability";
    /** Only the owned EditText creates this short-lived EditorInfo capability; never a destination grant. */
    public synchronized void stampEditor(Ticket ticket, Object owner, android.view.View view, android.view.inputmethod.EditorInfo info) {
        if (!live() || ticket == null || owner == null || ticket.owner != owner ||
                (current != ticket && pendingSource != ticket) || view == null || info == null ||
                !view.isAttachedToWindow() || !view.isFocused() || !view.hasWindowFocus()) return;
        android.view.View bound = localEditor == null ? null : localEditor.get();
        if (localEditor != null && bound != view) return;
        editorCapability = new android.os.Binder(); localEditor = new java.lang.ref.WeakReference<>(view);
        if (info.extras == null) info.extras = new android.os.Bundle();
        info.extras.putBinder(EDITOR_CAPABILITY, editorCapability);
    }
    public synchronized boolean ownsEditor(android.view.inputmethod.EditorInfo info) {
        android.view.View view = localEditor == null ? null : localEditor.get();
        Ticket source = current != null ? current : pendingSource;
        return live() && source != null && source.owner != null && editorCapability != null && view != null &&
            view.isAttachedToWindow() && view.isFocused() && view.hasWindowFocus() && info != null &&
            view.getContext().getPackageName().equals(info.packageName) && info.extras != null &&
            info.extras.getBinder(EDITOR_CAPABILITY) == editorCapability;
    }
    /** The active ASR service may request a keyboard handoff only for this live local editor, once. */
    public synchronized boolean claimKeyboardHandoff(android.view.inputmethod.EditorInfo info) {
        if (!ownsEditor(info) || current == null || current.saving || current.keyboardHandoff) return false;
        current.keyboardHandoff = true;
        return true;
    }
    private long deadline;
    private android.content.Context watched;
    private android.content.BroadcastReceiver screenOff;
    /** Application-context receiver survives the explicit IME switch without retaining the Service. */
    public synchronized void watch(android.content.Context context) {
        if (!live()) return;
        watched = context.getApplicationContext();
        Ticket watchedTicket = current;
        screenOff = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent intent) {
                synchronized (ImeTextEditDraft.this) {
                    if (screenOff == this && (current == watchedTicket || pending != null) &&
                            android.content.Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) clear();
                }
            }
        };
        try {
            android.content.IntentFilter filter = new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF);
            if (android.os.Build.VERSION.SDK_INT >= 33) watched.registerReceiver(screenOff, filter, android.content.Context.RECEIVER_NOT_EXPORTED);
            else watched.registerReceiver(screenOff, filter);
        } catch (RuntimeException failure) { clear(); }
    }
    public static final class Ticket {
        public String text;
        public final boolean history;
        private final Save save;
        private Object owner;
        private boolean saving, keyboardHandoff;
        private Ticket(String text, boolean history, Save save) { this.text = text; this.history = history; this.save = save; }
    }
    public ImeTextEditDraft(LongSupplier clock) { this.clock = clock; }
    private static boolean validText(String text) {
        if (text == null || text.isEmpty() || text.length() > 32768) return false;
        try {
            return java.nio.charset.StandardCharsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .encode(java.nio.CharBuffer.wrap(text)).remaining() <= 32768;
        } catch (java.nio.charset.CharacterCodingException invalid) { return false; }
    }
    public synchronized void begin(String text, boolean history, Save save) {
        clear();
        if (!validText(text) || (history && save == null)) return;
        deadline = clock.getAsLong() + LIFETIME_MS;
        current = new Ticket(text, history, save);
    }
    private boolean live() {
        if (clock.getAsLong() >= deadline) clear();
        return current != null || pending != null;
    }
    public synchronized Ticket claim(Object owner) {
        if (!live() || current == null || current.owner != null || owner == null) return null;
        current.owner = owner;
        return current;
    }
    public synchronized boolean valid(Ticket ticket, Object owner) {
        return live() && current == ticket && ticket != null && ticket.owner == owner && !ticket.saving;
    }
    public synchronized boolean save(Ticket ticket, Object owner, String text, Result result) {
        if (!valid(ticket, owner) || !validText(text)) return false;
        ticket.saving = true;
        if (!ticket.history) {
            current = null; pending = text; pendingSource = ticket; ticket.text = "";
            // Keep only this exact local editor's capability while its saved-source UI still owns focus.
            result.complete(true, "草稿暂存至本次编辑开始后5分钟；请手动返回目标输入框并切回语音输入法，再明确载入预览。不会自动输入。");
            return true;
        }
        boolean accepted;
        try { accepted = ticket.save.submit(text, (success, message) -> {
            synchronized (ImeTextEditDraft.this) {
                if (!live() || current != ticket || ticket.owner != owner) return;
                current = null; ticket.text = ""; editorCapability = null; localEditor = null;
            }
            result.complete(success, message);
        }); } catch (RuntimeException failure) { accepted = false; }
        if (!accepted && current == ticket) ticket.saving = false;
        return accepted;
    }
    public synchronized boolean pending() { return live() && pending != null; }
    /** Only a NEW explicit current-session action may take this value. Never a lifecycle callback. */
    public synchronized String adopt() {
        if (!pending()) return null;
        String text = pending; clear(); return text;
    }
    public synchronized void cancel(Ticket ticket, Object owner) {
        if (ticket != null && ticket.owner == owner && (current == ticket || pendingSource == ticket)) clear();
    }
    public synchronized void clear() {
        if (current != null) current.text = "";
        current = null; pending = null; pendingSource = null; deadline = 0;
        editorCapability = null; localEditor = null;
        if (watched != null && screenOff != null) {
            try { watched.unregisterReceiver(screenOff); } catch (RuntimeException ignored) { /* Already revoked. */ }
        }
        watched = null; screenOff = null;
    }
    public synchronized void expire() { live(); }
    public synchronized boolean active(Ticket ticket, Object owner) {
        return live() && current == ticket && ticket != null && ticket.owner == owner;
    }
}
