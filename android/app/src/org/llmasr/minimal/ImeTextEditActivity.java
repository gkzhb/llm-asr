package org.llmasr.minimal;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.llmasr.minimal.ime.ImeHistoryStore;
import org.llmasr.minimal.platform.ActivityWindow;
import org.llmasr.minimal.platform.ImeTextEditDraft;

/** Private same-process local editor. Never owns or sends to a host InputConnection. */
public final class ImeTextEditActivity extends Activity {
    private final ImeTextEditDraft drafts = ImeTextEditDraft.PROCESS;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ActivityWindow.BackRegistration back = new ActivityWindow.BackRegistration(this, this::onBackPressed);
    private ImeTextEditDraft.Ticket ticket;
    private EditText editor;
    private TextView status;
    private Button save, exit;
    private boolean visible, picker, finished, completed, keyboardRequested;
    private long pickerDeadline;
    private final Runnable timeout = () -> { drafts.expire(); if (!drafts.active(ticket, this)) cancel(); };
    private final Runnable clearPickerTransition = () -> { picker = false; if (!visible && !finished) cancel(); };
    private final Runnable requestKeyboard = this::showKeyboard;
    private boolean locked() {
        try {
            KeyguardManager keyguard = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            return keyguard == null || keyguard.isDeviceLocked();
        } catch (RuntimeException failure) { return true; }
    }
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (state != null || locked()) { finish(); return; }
        ticket = drafts.claim(this);
        if (ticket == null) { finish(); return; }
        LinearLayout panel = new LinearLayout(this); panel.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        status = new TextView(this);
        status.setText(ticket.history ? "编辑历史文字" : "编辑语音草稿");
        TextView privacy = new TextView(this);
        privacy.setText("文字键盘可读取此处文本；已请求不个性化学习。取消不会保存，也不会自动输入原应用。");
        panel.addView(privacy);
        panel.addView(status);
        editor = new EditText(this) {
            @Override public android.view.inputmethod.InputConnection onCreateInputConnection(EditorInfo info) {
                android.view.inputmethod.InputConnection connection = super.onCreateInputConnection(info);
                if (connection != null) drafts.stampEditor(ticket, ImeTextEditActivity.this, this, info);
                return connection;
            }
        }; editor.setSaveEnabled(false); editor.setFreezesText(false);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        editor.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        editor.setContentDescription(ticket.history ? "编辑这条历史文字" : "编辑临时语音草稿");
        editor.setText(ticket.text); editor.setMinLines(4); panel.addView(editor, new LinearLayout.LayoutParams(-1, -2));
        action(panel, "选择系统文字键盘", () -> {
            if (!admitted()) return;
            try {
                InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (manager == null) { status.setText("系统键盘选择暂不可用；请取消或使用系统键盘切换入口。"); return; }
                picker = true; pickerDeadline = android.os.SystemClock.elapsedRealtime() + 5000; manager.showInputMethodPicker();
                main.removeCallbacks(clearPickerTransition); main.postDelayed(clearPickerTransition, 5000);
            } catch (RuntimeException failure) { picker = false; status.setText("系统键盘选择暂不可用；未更改默认输入法。"); }
        });
        save = action(panel, ticket.history ? "保存历史修改" : "保存为待接纳草稿", this::save);
        exit = action(panel, "取消并返回", this::cancel);
        ScrollView scroll = new ScrollView(this); scroll.setSaveEnabled(false); scroll.addView(panel);
        setContentView(scroll);
        editor.requestFocus();
        editor.setSelection(editor.length());
        main.postDelayed(timeout, ImeTextEditDraft.LIFETIME_MS);
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        main.removeCallbacks(requestKeyboard);
        if (focused && !keyboardRequested && editor != null) main.post(requestKeyboard);
    }
    private void showKeyboard() {
        if (keyboardRequested || !admitted() || !editor.isAttachedToWindow() || !editor.hasWindowFocus() || !editor.isFocused()) return;
        keyboardRequested = true;
        try {
            InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (manager != null) {
                // Ensure the served EditorInfo is stamped with a focused, attached local editor.
                manager.restartInput(editor);
                manager.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT);
            }
        } catch (RuntimeException failure) { status.setText("无法自动打开文字键盘；请用下方按钮选择。"); }
    }
    private Button action(LinearLayout panel, String label, Runnable action) {
        Button button = new Button(this); button.setText(label); button.setContentDescription(label);
        button.setTooltipText(label); button.setMinimumHeight((int) (48 * getResources().getDisplayMetrics().density));
        button.setOnClickListener(v -> action.run()); panel.addView(button, new LinearLayout.LayoutParams(-1, -2)); return button;
    }
    private boolean admitted() {
        if (locked()) { cancel(); return false; }
        return visible && !finished && !isFinishing() && !isDestroyed() && drafts.valid(ticket, this);
    }
    private void save() {
        if (!admitted()) return;
        String text = editor.getText().toString();
        if (!ImeHistoryStore.validText(text)) { status.setText("文字不能为空，且最多32768个UTF-8字节；未保存，原文字保持不变。"); return; }
        save.setEnabled(false);
        boolean accepted = drafts.save(ticket, this, text, (success, message) -> main.post(() -> {
            if (locked()) { cancel(); return; }
            if (!visible || finished || isFinishing() || isDestroyed()) return;
            status.setText(message);
            if (success) {
                finished = true; editor.setText(""); editor.setEnabled(false);
                exit.setText("完成返回"); exit.setContentDescription("完成返回，保留已保存草稿");
                exit.setOnClickListener(v -> { if (visible && finished) { completed = true; finish(); } });
            }
            else { finished = true; editor.setText(""); editor.setEnabled(false); } // Failed/uncertain save is never silently retried.
        }));
        if (!accepted) { finished = true; drafts.cancel(ticket, this); editor.setText(""); editor.setEnabled(false); status.setText("编辑已失效或历史繁忙，未保存；请取消后重新打开。"); }
    }
    private void cancel() {
        drafts.cancel(ticket, this); finished = true;
        if (editor != null) editor.setText(""); finish();
    }
    @Override public void onBackPressed() { cancel(); }
    @Override protected void onResume() {
        super.onResume();
        if (picker && android.os.SystemClock.elapsedRealtime() >= pickerDeadline) { cancel(); return; }
        visible = true; picker = false; back.resumed();
        if (locked()) { cancel(); }
        else if (!finished && !drafts.active(ticket, this)) cancel();
    }
    @Override protected void onPause() {
        visible = false; back.paused();
        if (!picker && !finished) { drafts.cancel(ticket, this); if (editor != null) editor.setText(""); finish(); }
        super.onPause();
    }
    @Override protected void onStop() {
        if (!finished) cancel(); // Genuine picker windows may obscure/pause, but ordinary background STOP revokes.
        super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle state) { /* Never serialize draft/editor text. Recreation cancels. */ }
    @Override protected void onDestroy() {
        main.removeCallbacks(timeout); main.removeCallbacks(clearPickerTransition); main.removeCallbacks(requestKeyboard);
        if (!completed) drafts.cancel(ticket, this);
        if (editor != null) editor.setText(""); super.onDestroy();
    }
}
