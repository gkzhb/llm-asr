package org.llmasr.minimal;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import androidx.activity.ComponentActivity;
import org.llmasr.minimal.ime.ImeHistoryStore;
import org.llmasr.minimal.platform.ActivityWindow;
import org.llmasr.minimal.platform.ImeTextEditDraft;

/** Private same-process local editor. Never owns or sends to a host InputConnection. */
public final class ImeTextEditActivity extends ComponentActivity {
    private final ImeTextEditDraft drafts = ImeTextEditDraft.PROCESS;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ActivityWindow.BackRegistration back = new ActivityWindow.BackRegistration(this, this::onBackPressed);
    private ImeTextEditDraft.Ticket ticket;
    private EditText editor;
    private AppScreen screen;
    private String status="";
    private boolean savePending, saved;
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
        editor.setText(ticket.text); editor.setMinLines(4);
        screen=new AppScreen(this);
        setContentView(screen.getView());
        present();
        main.postDelayed(timeout, ImeTextEditDraft.LIFETIME_MS);
    }
    private void present() {
        if(screen==null)return;
        AppScreen.Page ui=new AppScreen.Page("private-editor");
        ui.title(ticket.history ? "编辑历史文字" : "编辑语音草稿");
        ui.text("文字键盘可读取此处文本；已请求不个性化学习。取消不会保存，也不会自动输入原应用。");
        ui.text(status);
        // Retain the cleared, disabled stamped view until the dialog exits; detaching it
        // during save completion would invalidate the current platform editor identity.
        ui.editor(editor,this::focusEditor);
        ui.secondary("选择系统文字键盘",visible && !finished,this::chooseKeyboard);
        ui.action(ticket.history ? "保存历史修改" : "保存为待接纳草稿",visible && !finished && !savePending,this::save);
        ui.secondary(saved?"完成返回":"取消并返回",visible,this::exitEditor);
        screen.show(ui);
    }
    /** Color the retained native editor from the containing Material surface. */
    static void colorEditor(EditText field, int onSurface) {
        field.setTextColor(onSurface);
        field.setHintTextColor(onSurface);
        field.setHighlightColor((onSurface & 0x00ffffff) | 0x42000000);
        GradientDrawable caret = new GradientDrawable();
        int width = Math.max(2, Math.round(2 * field.getResources().getDisplayMetrics().density));
        caret.setSize(width, 0);
        caret.setColor(onSurface);
        field.setTextCursorDrawable(caret);
    }
    private void focusEditor() {
        if(finished || isDestroyed() || isFinishing())return;
        editor.requestFocus(); editor.setSelection(editor.length());
        if(editor.hasWindowFocus() && !keyboardRequested)main.post(requestKeyboard);
    }
    private void chooseKeyboard() {
        if (!admitted()) return;
        try {
            InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (manager == null) { showStatus("系统键盘选择暂不可用；请取消或使用系统键盘切换入口。"); return; }
            picker = true; pickerDeadline = android.os.SystemClock.elapsedRealtime() + 5000; manager.showInputMethodPicker();
            main.removeCallbacks(clearPickerTransition); main.postDelayed(clearPickerTransition, 5000);
        } catch (RuntimeException failure) { picker = false; showStatus("系统键盘选择暂不可用；未更改默认输入法。"); }
    }
    private void exitEditor() {
        if(!visible)return;
        if(saved && finished) { completed = true; finish(); }
        else cancel();
    }
    private void showStatus(String message) { status=message; present(); }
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
        } catch (RuntimeException failure) { showStatus("无法自动打开文字键盘；请用下方按钮选择。"); }
    }
    private boolean admitted() {
        if (locked()) { cancel(); return false; }
        return visible && !finished && !isFinishing() && !isDestroyed() && drafts.valid(ticket, this);
    }
    private void save() {
        if (savePending || !admitted()) return;
        String text = editor.getText().toString();
        if (!ImeHistoryStore.validText(text)) { showStatus("文字不能为空，且最多32768个UTF-8字节；未保存，原文字保持不变。"); return; }
        savePending=true; present();
        boolean accepted = drafts.save(ticket, this, text, (success, message) -> main.post(() -> {
            if (locked()) { cancel(); return; }
            if (!visible || finished || isFinishing() || isDestroyed()) return;
            finished=true; saved=success; editor.setText(""); editor.setEnabled(false);
            showStatus(message); // Failed/uncertain save is never silently retried.
        }));
        if (!accepted) { finished = true; drafts.cancel(ticket, this); editor.setText(""); editor.setEnabled(false); showStatus("编辑已失效或历史繁忙，未保存；请取消后重新打开。"); }
    }
    private void cancel() {
        drafts.cancel(ticket, this); finished = true;
        if (editor != null) editor.setText(""); finish();
    }
    // Both Back paths must revoke this Activity's draft before its controlled finish.
    @android.annotation.SuppressLint("MissingSuperCall")
    @Override public void onBackPressed() { cancel(); }
    @Override protected void onResume() {
        super.onResume();
        if (picker && android.os.SystemClock.elapsedRealtime() >= pickerDeadline) { cancel(); return; }
        visible = true; picker = false; back.resumed();
        if (locked()) { cancel(); }
        else if (!finished && !drafts.active(ticket, this)) cancel();
        else present();
    }
    @Override protected void onPause() {
        visible = false; back.paused();
        if (!picker && !finished) { drafts.cancel(ticket, this); if (editor != null) editor.setText(""); finish(); }
        present(); super.onPause();
    }
    @Override protected void onStop() {
        if (!finished) cancel(); // Genuine picker windows may obscure/pause, but ordinary background STOP revokes.
        super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        // ComponentActivity lifecycle/saved-state owners must advance; the editor and ComposeView have saving disabled.
        super.onSaveInstanceState(state);
    }
    @Override protected void onDestroy() {
        main.removeCallbacks(timeout); main.removeCallbacks(clearPickerTransition); main.removeCallbacks(requestKeyboard);
        if (!completed) drafts.cancel(ticket, this);
        if (editor != null) editor.setText(""); super.onDestroy();
    }
}
