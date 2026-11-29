package org.llmasr.minimal.asr;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.llmasr.minimal.audio.RecordingControl;

/** Synchronous JNI entry point. Construction does not load the library.
 * InferenceAdapter owns lazy loading and per-request listener creation.
 */
public final class JniNativeTranscription implements NativeTranscription {
    private static native double prepareNative(String config, String cache, InferencePhaseListener listener);
    private static native void releaseNative();
    private static native double prepareBackendNative(String config, String cache, int backend, InferencePhaseListener listener);
    private static native byte[] executionReportNative();
    private static native boolean enginePoisonedNative();
    public double prepare(String config, String cache, org.llmasr.minimal.model.InferenceBackend backend, InferencePhaseListener listener) {
        return prepareBackendNative(config, cache, backend.code, listener);
    }
    public byte[] executionReport() { return executionReportNative(); }
    public boolean enginePoisoned() { return enginePoisonedNative(); }
    public double prepare(String config, String cache, InferencePhaseListener listener) { return prepareNative(config, cache, listener); }
    public void release() { releaseNative(); }
    private static native byte[] transcribe(String config, String wav, String language, String cache);
    private static native byte[] transcribeWithListener(String config, String wav, String language, String cache, InferencePhaseListener listener);

    // Approved package staging does not include this asset. An isolated, private
    // development route can supply this exact basename and content; no paths or
    // model selection are accepted from the user, shared storage, or ASR catalog.
    private static final String SILERO_ASSET = "silero-vad-v63-direct.mnn";
    private static final int SILERO_BYTES = 1255144;
    private static final String SILERO_SHA = "a2bb05b566c4a3e1690d0d629b062a4625a0b02e05ad1838e669ef885454d01f";
    private static native int observeSileroNative(byte[] model, byte[] pcm16le, RecordingControl control);

    @FunctionalInterface public interface SileroAsset {
        InputStream open(String name) throws IOException;
    }

    /** Only App manual-stop workers call this, after the existing DSO is resident. */
    public int observeSilero(SileroAsset asset, byte[] pcm16le, RecordingControl control) throws IOException {
        byte[] model = readFixedSilero(asset, control);
        return model == null || control.cancelled() ? 0 : observeSileroNative(model, pcm16le, control);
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
}
