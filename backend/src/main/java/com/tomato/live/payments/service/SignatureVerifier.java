package com.tomato.live.payments.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Verifies {@code X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}.
 * <p>
 * Order of checks (security reasoning): header shape (400, reveals nothing secret) → HMAC over the exact
 * raw bytes (401 {@code INVALID_SIGNATURE}) → timestamp window (401 {@code STALE_WEBHOOK}). The window is
 * checked only after the signature, so an unsigned caller learns nothing about the server clock or the
 * tolerance, and a stale-but-genuine replay is told apart from a forgery only by someone holding the secret.
 * The compare uses {@link MessageDigest#isEqual} on the decoded bytes (constant time), over every
 * candidate {@code v1} without short-circuiting. Neither the secret nor the signature is ever logged.
 */
@Component
public class SignatureVerifier {

    static final int MAX_HEADER_LENGTH = 1024;
    private static final int MAX_TIMESTAMP_DIGITS = 12;
    private static final int SIGNATURE_BYTES = 32;
    private static final String HMAC = "HmacSHA256";

    private final byte[] secret;
    private final Duration tolerance;
    private final Clock clock;

    @Autowired
    public SignatureVerifier(AppProperties properties) {
        this(properties.webhook().secret(), properties.webhook().tolerance(), Clock.systemUTC());
    }

    SignatureVerifier(String secret, Duration tolerance, Clock clock) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.tolerance = tolerance;
        this.clock = clock;
    }

    /** A parsed header: {@code t} as written (it is part of the signed text) and every well-formed {@code v1}. */
    record Header(String timestampText, long timestamp, List<byte[]> signatures) {
    }

    /** Returns the signed timestamp (unix seconds) when the signature and the window are valid. */
    public long verify(String header, byte[] rawBody) {
        Header parsed = parseHeader(header);
        byte[] expected = hmac(parsed.timestampText(), rawBody == null ? new byte[0] : rawBody);
        boolean match = false;
        for (byte[] candidate : parsed.signatures()) {
            match |= MessageDigest.isEqual(expected, candidate); // no short-circuit: every candidate is compared
        }
        if (!match) {
            throw new ApiException(ErrorCode.INVALID_SIGNATURE, "Signature does not match the request body");
        }
        long skew = Math.abs(clock.instant().getEpochSecond() - parsed.timestamp());
        if (skew > tolerance.getSeconds()) {
            throw new ApiException(ErrorCode.STALE_WEBHOOK, "Webhook timestamp is outside the allowed window",
                    Map.of("tolerance_seconds", tolerance.getSeconds()));
        }
        return parsed.timestamp();
    }

    /**
     * {@code t=<digits>} exactly once and at least one {@code v1=<64 hex chars>}; whitespace around parts
     * and values is tolerated, unknown keys (e.g. {@code v0}) are ignored, and a malformed {@code v1} is
     * skipped as long as another one is well-formed. Anything else → 400 {@code MALFORMED_SIGNATURE}.
     */
    static Header parseHeader(String header) {
        if (header == null || header.isBlank()) {
            throw malformed("Missing X-Signature header");
        }
        if (header.length() > MAX_HEADER_LENGTH) {
            throw malformed("X-Signature header is too long");
        }
        String timestampText = null;
        int v1Entries = 0;
        List<byte[]> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            String entry = part.trim();
            if (entry.isEmpty()) {
                continue;
            }
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                throw malformed("X-Signature must look like t=<unix>,v1=<hex>");
            }
            String key = entry.substring(0, eq).trim();
            String value = entry.substring(eq + 1).trim();
            switch (key) {
                case "t" -> {
                    if (timestampText != null) {
                        throw malformed("X-Signature has more than one t");
                    }
                    timestampText = value;
                }
                case "v1" -> {
                    v1Entries++;
                    byte[] decoded = decodeSignature(value);
                    if (decoded != null) {
                        signatures.add(decoded);
                    }
                }
                default -> { /* unknown scheme versions are ignored */ }
            }
        }
        if (timestampText == null || !isUnixSeconds(timestampText)) {
            throw malformed("X-Signature needs t=<unix seconds>");
        }
        if (v1Entries == 0 || signatures.isEmpty()) {
            throw malformed("X-Signature needs v1=<64 hex characters>");
        }
        return new Header(timestampText, Long.parseLong(timestampText), signatures);
    }

    private static ApiException malformed(String message) {
        return new ApiException(ErrorCode.MALFORMED_SIGNATURE, message);
    }

    private static boolean isUnixSeconds(String text) {
        if (text.isEmpty() || text.length() > MAX_TIMESTAMP_DIGITS) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    /** The 32 decoded bytes, or null when the value is not 64 hex characters. */
    private static byte[] decodeSignature(String value) {
        if (value.length() != SIGNATURE_BYTES * 2 || !isHex(value)) {
            return null;
        }
        return HexFormat.of().parseHex(value);
    }

    private static boolean isHex(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (!HexFormat.isHexDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private byte[] hmac(String timestampText, byte[] body) {
        try {
            Mac mac = Mac.getInstance(HMAC); // Mac is not thread-safe: one per call
            mac.init(new SecretKeySpec(secret, HMAC));
            mac.update(timestampText.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            mac.update(body);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    /** The signature a provider would send (tests and the signing script mirror this). */
    static String sign(String secret, String timestampText, byte[] body) {
        return HexFormat.of().formatHex(new SignatureVerifier(secret, Duration.ofSeconds(300), Clock.systemUTC())
                .hmac(timestampText, body));
    }
}
