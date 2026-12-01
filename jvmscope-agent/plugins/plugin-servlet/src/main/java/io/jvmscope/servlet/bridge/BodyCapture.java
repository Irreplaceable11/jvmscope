package io.jvmscope.servlet.bridge;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

final class BodyCapture {
    private final int limit;
    private final boolean multipart;
    private final ByteArrayOutputStream bytes;
    private StringBuilder chars;
    private boolean truncated;
    private final Map<String, String> parts = new LinkedHashMap<>();

    BodyCapture(int limit, boolean multipart) {
        this.limit = limit;
        this.multipart = multipart;
        bytes = new ByteArrayOutputStream(Math.min(128, limit));
    }

    void byteRead(int value) {
        if (value < 0 || multipart) return;
        if (bytes.size() < limit) bytes.write(value);
        else truncated = true;
    }

    void bytesRead(byte[] input, int off, int count) {
        if (count <= 0 || multipart) return;
        int fit = Math.min(count, limit - bytes.size());
        bytes.write(input, off, fit);
        if (fit < count) truncated = true;
    }

    BufferedReader reader(BufferedReader original) {
        if (multipart) return original;
        chars = new StringBuilder();
        Reader tee = new FilterReader(original) {
            @Override public int read(char[] input, int off, int length) throws IOException {
                int count = super.read(input, off, length);
                if (count > 0) {
                    int fit = Math.min(limit - chars.length(), count);
                    chars.append(input, off, fit);
                    if (fit < count) truncated = true;
                }
                return count;
            }
        };
        return new BufferedReader(tee);
    }

    String text(String encoding) {
        Charset charset = StandardCharsets.UTF_8;
        if (encoding != null) {
            try { charset = Charset.forName(encoding); } catch (IllegalArgumentException ignored) {}
        }
        byte[] body = chars == null ? bytes.toByteArray() : chars.toString().getBytes(charset);
        if (body.length > limit) truncated = true;
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.IGNORE)
                    .onUnmappableCharacter(CodingErrorAction.IGNORE)
                    .decode(ByteBuffer.wrap(body, 0, Math.min(limit, body.length))).toString();
        } catch (java.nio.charset.CharacterCodingException ignored) {
            return "";
        }
    }

    boolean truncated() { return truncated; }
    boolean partLimitReached() { return !multipart || parts.size() >= 50; }
    Map<String, String> parts() { return parts; }
    void part(String name, long size) {
        if (!partLimitReached() && name != null) parts.put(name.substring(0, Math.min(name.length(), 512)), Long.toString(size));
    }
}
