package org.llmasr.vadexperiment;

import android.app.Activity;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/** Offline, manual, synthetic-only experiment. Never consumes an Intent or user data. */
public final class ProbeActivity extends Activity {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private Button start;
    private TextView output;

    private static native int evaluateFixed(int privateReadOnlyFd, int sampleCase);

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int inset = (int) (16 * getResources().getDisplayMetrics().density + 0.5f);
        body.setPadding(inset, inset, inset, inset);
        TextView scope = new TextView(this);
        scope.setText(ProbeResult.SCOPE);
        start = new Button(this);
        start.setText("运行合成探针");
        output = new TextView(this);
        output.setText("尚未运行。合成样本：静音、固定三角波。");
        output.setTextIsSelectable(true);
        body.addView(scope);
        body.addView(start);
        body.addView(output);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(body, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        start.setOnClickListener(view -> begin());
    }

    private void begin() {
        if (!BUSY.compareAndSet(false, true)) {
            output.setText("探针仍在运行，请稍后重试。");
            return;
        }
        start.setEnabled(false);
        output.setText("正在校验固定模型并运行探针…");
        try {
            new Thread(this::work, "synthetic-vad-probe").start();
        } catch (RuntimeException | OutOfMemoryError failure) {
            BUSY.set(false);
            render(ProbeResult.START_ERROR);
        }
    }

    private void work() {
        String result = ProbeResult.RUN_ERROR;
        try {
            result = runProbe();
        } catch (IOException failure) {
            result = ProbeResult.MODEL_ERROR;
        } catch (LinkageError failure) {
            result = ProbeResult.LOAD_ERROR;
        } catch (RuntimeException | OutOfMemoryError failure) {
            result = ProbeResult.RUN_ERROR;
        } finally {
            BUSY.set(false);
            String message = result;
            runOnUiThread(() -> render(message));
        }
    }

    private void render(String message) {
        if (!isFinishing() && !isDestroyed()) {
            output.setText(message);
            start.setEnabled(true);
        }
    }

    private String runProbe() throws IOException {
        long started = SystemClock.elapsedRealtime();
        File tmp = File.createTempFile("vad-fixed-", ".mnn", getNoBackupFilesDir());
        boolean unlinked = false;
        try {
            try (InputStream source = getAssets().open(FixedModel.NAME);
                 FileOutputStream target = new FileOutputStream(tmp)) {
                FixedModel.verifyAndCopy(source, target); // exact length/SHA of real asset bytes
            }
            try (ParcelFileDescriptor model = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)) {
                if (!tmp.delete()) throw new IOException("private unlink failed");
                unlinked = true; // no writable descriptor or pathname remains
                verifyOpenModel(model);
                System.loadLibrary("silero_vad_probe_jni"); // one DT_NEEDED for the frozen VAD DSO
                int silence = evaluateFixed(model.getFd(), 0);
                if (!ProbeResult.isDecision(silence)) {
                    return ProbeResult.silenceFailed(SystemClock.elapsedRealtime() - started);
                }
                verifyOpenModel(model); // rehash the same open inode before each native call
                int triangle = evaluateFixed(model.getFd(), 1);
                return ProbeResult.bothRan(silence, triangle, SystemClock.elapsedRealtime() - started);
            }
        } finally {
            if (!unlinked && tmp.exists() && !tmp.delete()) throw new IOException("private cleanup failed");
        }
    }

    private static void verifyOpenModel(ParcelFileDescriptor model) throws IOException {
        // dup keeps identity; use a positional channel rewind because dup shares offset.
        try (ParcelFileDescriptor.AutoCloseInputStream source = new ParcelFileDescriptor.AutoCloseInputStream(
                ParcelFileDescriptor.dup(model.getFileDescriptor()))) {
            source.getChannel().position(0);
            FixedModel.verifyAndCopy(source, null);
            source.getChannel().position(0);
        }
    }
}
