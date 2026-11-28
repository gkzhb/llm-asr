package org.llmasr.vadexperiment;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class FixedModel {
    static final String NAME = "silero-direct.mnn";
    static final int BYTES = 1255144;
    static final String SHA256 = "a2bb05b566c4a3e1690d0d629b062a4625a0b02e05ad1838e669ef885454d01f";

    private FixedModel() {}

    static void verifyAndCopy(InputStream input, OutputStream copy) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] chunk = new byte[16384];
            int remaining = BYTES;
            while (remaining != 0) {
                int got = input.read(chunk, 0, Math.min(chunk.length, remaining));
                if (got <= 0) throw new IOException("model truncated");
                sha.update(chunk, 0, got);
                if (copy != null) copy.write(chunk, 0, got);
                remaining -= got;
            }
            if (input.read() != -1) throw new IOException("model oversized");
            byte[] expected = new byte[32];
            for (int i = 0; i < expected.length; i++) {
                expected[i] = (byte) Integer.parseInt(SHA256.substring(2 * i, 2 * i + 2), 16);
            }
            if (!MessageDigest.isEqual(expected, sha.digest())) throw new IOException("model SHA mismatch");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("model digest unavailable", e);
        }
    }
}
