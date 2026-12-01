package io.jvmscope.servlet.bridge;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.Part;
import jakarta.servlet.ServletException;
import java.io.BufferedReader;
import java.io.IOException;
import java.util.Collection;
import java.util.Map;

public final class JakartaRequest extends HttpServletRequestWrapper {
    private final BodyCapture capture;
    private ServletInputStream stream;
    private BufferedReader reader;

    public JakartaRequest(HttpServletRequest request, int limit, boolean multipart) {
        super(request);
        capture = new BodyCapture(limit, multipart);
    }

    @Override public ServletInputStream getInputStream() throws IOException {
        if (stream == null) {
            final ServletInputStream source = super.getInputStream();
            stream = new ServletInputStream() {
                @Override public int read() throws IOException {
                    int value = source.read();
                    capture.byteRead(value);
                    return value;
                }
                @Override public int read(byte[] buffer, int off, int length) throws IOException {
                    int count = source.read(buffer, off, length);
                    capture.bytesRead(buffer, off, count);
                    return count;
                }
                @Override public boolean isFinished() { return source.isFinished(); }
                @Override public boolean isReady() { return source.isReady(); }
                @Override public void setReadListener(ReadListener listener) { source.setReadListener(listener); }
                @Override public int available() throws IOException { return source.available(); }
                @Override public void close() throws IOException { source.close(); }
            };
        }
        return stream;
    }

    @Override public BufferedReader getReader() throws IOException {
        if (reader == null) reader = capture.reader(super.getReader());
        return reader;
    }

    @Override public Collection<Part> getParts() throws IOException, ServletException {
        Collection<Part> parts = super.getParts();
        try {
            int seen = 0;
            for (Part part : parts) {
                if (seen++ >= 50 || capture.partLimitReached()) break;
                capture.part(part.getName(), part.getSize());
            }
        } catch (RuntimeException ignored) {
            // Metadata inspection must not change the application's successful getParts call.
        }
        return parts;
    }

    @Override public Part getPart(String name) throws IOException, ServletException {
        Part part = super.getPart(name);
        if (part != null && !capture.partLimitReached()) {
            try { capture.part(part.getName(), part.getSize()); } catch (RuntimeException ignored) {}
        }
        return part;
    }

    public String capturedText() { return capture.text(getCharacterEncoding()); }
    public boolean captureTruncated() { return capture.truncated(); }
    public Map<String, String> capturedParts() { return capture.parts(); }
}
