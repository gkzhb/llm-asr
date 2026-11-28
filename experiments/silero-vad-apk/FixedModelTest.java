package org.llmasr.vadexperiment;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Host-only verification of the exact runtime copy/hash method; no inference. */
public final class FixedModelTest {
    private static void rejects(byte[] input, String message) throws IOException {
        try {
            FixedModel.verifyAndCopy(new ByteArrayInputStream(input), null);
            throw new AssertionError("invalid model accepted");
        } catch (IOException expected) {
            if (!message.equals(expected.getMessage())) throw expected;
        }
    }

    public static void main(String[] args) throws IOException {
        byte[] admitted = Files.readAllBytes(Path.of(args[0]));
        ByteArrayOutputStream copy = new ByteArrayOutputStream();
        FixedModel.verifyAndCopy(new ByteArrayInputStream(admitted), copy);
        if (!Arrays.equals(admitted, copy.toByteArray())) throw new AssertionError("copy changed");
        FixedModel.verifyAndCopy(new ByteArrayInputStream(copy.toByteArray()), null);
        rejects(Arrays.copyOf(admitted, admitted.length - 1), "model truncated");
        rejects(Arrays.copyOf(admitted, admitted.length + 1), "model oversized");
        byte[] tampered = admitted.clone();
        tampered[tampered.length / 2] ^= 1;
        rejects(tampered, "model SHA mismatch");
        System.out.println("PASS fixed asset hash/unchanged copy/reopen/truncated/oversized/tampered");
    }
}
