package com.tomato.live.payments.controller;

import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.error.ErrorResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Caps the body of the public webhook BEFORE anything buffers it (the endpoint has no authentication, so
 * the HMAC check cannot protect memory). Registered for exactly {@code /api/payments/webhook}, before Spring
 * Security, and independent of the Content-Type (it never looks at it). The path is matched on the servlet path
 * (decoded, without {@code ;params}), the same string the container used to pick the servlet.
 * <ul>
 *   <li>A declared {@code Content-Length} above the cap is refused without reading a byte.</li>
 *   <li>With no {@code Content-Length} (chunked) the body is read through {@link #readAtMost} (never more than
 *       cap+1 bytes) and, if it fits, replayed to the rest of the chain; if not, the request is refused.</li>
 * </ul>
 * Refusal = 400 {@code VALIDATION_FAILED} in the standard envelope with {@code details.max_body_bytes} (the
 * vocabulary has no 413). No DB access happens; the log line carries sizes only, never the body.
 */
public class WebhookBodyLimitFilter extends OncePerRequestFilter {

    public static final String PATH = "/api/payments/webhook";

    private static final Logger log = LoggerFactory.getLogger(WebhookBodyLimitFilter.class);

    private final int maxBodyBytes;
    private final ErrorResponseWriter errorWriter;

    public WebhookBodyLimitFilter(int maxBodyBytes, ErrorResponseWriter errorWriter) {
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException("maxBodyBytes must be > 0");
        }
        this.maxBodyBytes = maxBodyBytes;
        this.errorWriter = errorWriter;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !PATH.equals(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long declared = request.getContentLengthLong();
        if (declared > maxBodyBytes) {
            reject(request, response, declared);
            return;
        }
        if (declared >= 0) {
            chain.doFilter(request, response);
            return;
        }
        byte[] body = readAtMost(request.getInputStream(), maxBodyBytes);
        if (body == null) {
            reject(request, response, -1);
            return;
        }
        chain.doFilter(new ReplayedBodyRequest(request, body), response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, long declared) throws IOException {
        log.warn("event=payment_webhook_body_too_large max_body_bytes={} declared_length={}", maxBodyBytes, declared);
        errorWriter.write(request, response, HttpServletResponse.SC_BAD_REQUEST, ErrorCode.VALIDATION_FAILED,
                "Request body exceeds the maximum of " + maxBodyBytes + " bytes",
                Map.of("max_body_bytes", maxBodyBytes));
    }

    /**
     * Reads the stream fully but never more than {@code max + 1} bytes.
     *
     * @return the bytes, or {@code null} when the stream holds more than {@code max} bytes
     */
    static byte[] readAtMost(InputStream in, int max) throws IOException {
        byte[] bytes = in.readNBytes(max + 1);
        return bytes.length > max ? null : bytes;
    }

    /** Serves the already-read body again through both {@code getInputStream()} and {@code getReader()}. */
    private static final class ReplayedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;
        private boolean streamUsed;
        private boolean readerUsed;

        ReplayedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            if (readerUsed) {
                throw new IllegalStateException("getReader() has already been called");
            }
            streamUsed = true;
            return new ReplayStream(body);
        }

        @Override
        public BufferedReader getReader() {
            if (streamUsed) {
                throw new IllegalStateException("getInputStream() has already been called");
            }
            readerUsed = true;
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.ISO_8859_1 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body), charset));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }

    private static final class ReplayStream extends ServletInputStream {

        private final ByteArrayInputStream in;

        ReplayStream(byte[] body) {
            this.in = new ByteArrayInputStream(body);
        }

        @Override
        public int read() {
            return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
            return in.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
            return in.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException("async reads are not supported");
        }
    }
}
