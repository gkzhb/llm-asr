package org.llmasr.minimal.asr;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.llmasr.minimal.audio.RecordingControl;
import org.llmasr.minimal.model.InferenceBackend;

/** Synchronous JNI entry point. Construction does not load the library.
 * InferenceAdapter owns lazy loading and per-request listener creation.
 */
public final class JniNativeTranscription implements NativeTranscription {
    private static native double prepareNative(String config, String cache, InferencePhaseListener listener);
    private static native void releaseNative();
    private static native double prepareBackendNative(String config, String cache, int backend, InferencePhaseListener listener);
    private static native byte[] executionReportNative();
    private static native boolean enginePoisonedNative();
    public double prepare(String config, String cache, InferenceBackend backend, InferencePhaseListener listener) {
        return prepareBackendNative(config, cache, backend.code, listener);
    }
    public byte[] executionReport() { return executionReportNative(); }
    public boolean enginePoisoned() { return enginePoisonedNative(); }
    public double prepare(String config, String cache, InferencePhaseListener listener) { return prepareNative(config, cache, listener); }
    public void release() { releaseNative(); }
    private static native byte[] transcribe(String config, String wav, String language, String cache);
    private static native byte[] transcribeWithListener(String config, String wav, String language, String cache, InferencePhaseListener listener);
    private static native byte[] transcribeWithContext(String config, String wav, String language, String cache,
                                                       String hotwordContext, InferencePhaseListener listener);

    // Only this packaged Silero asset is admitted. Never read model bytes from
    // user paths, shared storage or the ASR model catalog.
    private static final String SILERO_ASSET = "silero-vad-v63-direct.mnn";
    private static final int SILERO_BYTES = 1255144;
    private static final String SILERO_SHA = "a2bb05b566c4a3e1690d0d629b062a4625a0b02e05ad1838e669ef885454d01f";
    private static native int observeSileroNative(byte[] model, byte[] pcm16le, RecordingControl control);
    // Explicit expected backend prevents a stale/mismatched resident from admitting capture.
    private static native long openSileroNative(byte[] model, String config, String cache, int backend);
    private static native float stepSileroNative(long id, short[] frame, int count);
    private static native void closeSileroNative(long id);

    @FunctionalInterface public interface SileroAsset {
        InputStream open(String name) throws IOException;
    }

    /** Only App manual-stop workers call this, after the existing DSO is resident. */
    public int observeSilero(SileroAsset asset, byte[] pcm16le, RecordingControl control) throws IOException {
        byte[] model = readFixedSilero(asset, control);
        return model == null || control.cancelled() ? 0 : observeSileroNative(model, pcm16le, control);
    }

    public static final class SileroStream implements AutoCloseable {
        private long id;
        private SileroStream(long id) { this.id = id; }
        public float score(short[] frame, int count) {
            if (id == 0) throw new IllegalStateException("Silero stream closed");
            return stepSileroNative(id, frame, count);
        }
        @Override public void close() {
            if (id == 0) return;
            closeSileroNative(id);
            id = 0; // A failed close must not be mistaken for successful release.
        }
    }

    public SileroStream openSilero(SileroAsset asset, RecordingControl control, String config, String cache,
                                   InferenceBackend backend) throws IOException {
        byte[] model = readFixedSilero(asset, control);
        if (control.cancelled()) throw new java.util.concurrent.CancellationException("录音已取消");
        if (model == null) throw new IOException("实时语音模型校验失败");
        // Allocate the Java owner before admitting native state.
        SileroStream stream = new SileroStream(0);
        stream.id = openSileroNative(model, config, cache, backend.code);
        if (stream.id == 0) throw new IOException("无法开始实时语音检测");
        return stream;
    }

    private static byte[] readFixedSilero(SileroAsset asset, RecordingControl control) throws IOException {
        if (control.cancelled()) return null;
        try (InputStream input = asset.open(SILERO_ASSET)) {
            if (input == null) return null;
            byte[] data = new byte[SILERO_BYTES];
            int offset = 0;
            while (offset < data.length) {
                if (control.cancelled()) return null;
                int count = input.read(data, offset, Math.min(data.length - offset, 8192));
                if (count <= 0) return null;
                offset += count;
            }
            if (input.read() != -1 || control.cancelled()) return null;
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha.digest(data);
            for (int i = 0; i < digest.length; i++) {
                int expected = Integer.parseInt(SILERO_SHA.substring(i * 2, i * 2 + 2), 16);
                if ((digest[i] & 0xff) != expected) return null;
            }
            return data;
        } catch (NoSuchAlgorithmException unavailable) {
            return null;
        }
    }

    @Override public byte[] invokeWithListener(String config, String wav, String language, String cache,
                                               InferencePhaseListener listener) {
        if (listener == null) return transcribe(config, wav, language, cache);
        return transcribeWithListener(config, wav, language, cache, listener);
    }

    @Override public byte[] invokeWithContext(String config, String wav, String language, String cache,
                                              String hotwordContext, InferencePhaseListener listener) {
        if (hotwordContext != null && hotwordContext.isEmpty()) {
            return invokeWithListener(config, wav, language, cache, listener);
        }
        return transcribeWithContext(config, wav, language, cache, hotwordContext, listener);
    }
}
