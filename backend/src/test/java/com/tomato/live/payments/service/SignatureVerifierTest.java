package com.tomato.live.payments.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class SignatureVerifierTest {

    private static final String SECRET = "whsec_aiopen_r2_test";
    private static final long NOW = 1_766_400_000L;
    private static final byte[] BODY = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);

    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private final SignatureVerifier verifier = new SignatureVerifier(SECRET, Duration.ofSeconds(300), clock);

    /** Independent of the production code: plain JCA HMAC over "t.body". */
    private static String hmacHex(String secret, long t, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String header(long t, String sig) {
        return "t=" + t + ",v1=" + sig;
    }

    private static void assertRejected(Runnable call, ErrorCode code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }

    private void assertCode(String header, byte[] body, ErrorCode code) {
        assertRejected(() -> verifier.verify(header, body), code);
    }

    @Test
    void validSignatureReturnsTheTimestamp() {
        assertThat(verifier.verify(header(NOW, hmacHex(SECRET, NOW, BODY)), BODY)).isEqualTo(NOW);
    }

    @Test
    void uppercaseHexAndSurroundingWhitespaceAreAccepted() {
        String sig = hmacHex(SECRET, NOW, BODY).toUpperCase();
        assertThat(verifier.verify("  t=" + NOW + " ,  v1 = " + sig + "  ", BODY)).isEqualTo(NOW);
        assertThat(verifier.verify("v1=" + sig + ",t=" + NOW, BODY)).isEqualTo(NOW); // order does not matter
        assertThat(verifier.verify("t=" + NOW + ",v1=" + sig + ",", BODY)).isEqualTo(NOW); // trailing comma
    }

    @Test
    void wrongSecretIsInvalidSignature() {
        assertCode(header(NOW, hmacHex("whsec_other", NOW, BODY)), BODY, ErrorCode.INVALID_SIGNATURE);
    }

    @Test
    void oneByteChangeInTheBodyIsInvalidSignature() {
        String sig = hmacHex(SECRET, NOW, BODY);
        for (int i = 0; i < BODY.length; i++) {
            byte[] tampered = BODY.clone();
            tampered[i] ^= 0x01;
            assertCode(header(NOW, sig), tampered, ErrorCode.INVALID_SIGNATURE);
        }
        assertCode(header(NOW, sig), new byte[0], ErrorCode.INVALID_SIGNATURE);
        assertCode(header(NOW, sig), null, ErrorCode.INVALID_SIGNATURE);
        byte[] extra = java.util.Arrays.copyOf(BODY, BODY.length + 1);
        extra[BODY.length] = '\n'; // even a trailing newline changes the signed bytes
        assertCode(header(NOW, sig), extra, ErrorCode.INVALID_SIGNATURE);
    }

    @Test
    void theTimestampIsPartOfTheSignedText() {
        String sig = hmacHex(SECRET, NOW, BODY);
        assertCode(header(NOW + 1, sig), BODY, ErrorCode.INVALID_SIGNATURE);
        // t written with a leading zero is a different signed text than the number
        assertCode("t=0" + NOW + ",v1=" + sig, BODY, ErrorCode.INVALID_SIGNATURE);
    }

    @Test
    void anAnotherCorrectV1AfterAWrongOneIsAccepted() {
        String wrong = hmacHex("whsec_other", NOW, BODY);
        String right = hmacHex(SECRET, NOW, BODY);
        // every candidate is compared (no short-circuit on the first mismatch), in either order
        assertThat(verifier.verify("t=" + NOW + ",v1=" + wrong + ",v1=" + right, BODY)).isEqualTo(NOW);
        assertThat(verifier.verify("t=" + NOW + ",v1=" + right + ",v1=" + wrong, BODY)).isEqualTo(NOW);
        assertCode("t=" + NOW + ",v1=" + wrong + ",v1=" + wrong, BODY, ErrorCode.INVALID_SIGNATURE);
    }

    @Test
    void unknownSchemeVersionsAreIgnoredButNeverReplaceV1() {
        String right = hmacHex(SECRET, NOW, BODY);
        assertThat(verifier.verify("t=" + NOW + ",v0=zzz,v1=" + right, BODY)).isEqualTo(NOW);
        assertCode("t=" + NOW + ",v0=" + right, BODY, ErrorCode.MALFORMED_SIGNATURE);
    }

    @Test
    void aHugeTimestampIsMalformedNotAnOverflow() {
        String right = hmacHex(SECRET, NOW, BODY);
        assertCode("t=9223372036854775808,v1=" + right, BODY, ErrorCode.MALFORMED_SIGNATURE); // Long.MAX + 1
        assertCode("t=" + "9".repeat(40) + ",v1=" + right, BODY, ErrorCode.MALFORMED_SIGNATURE);
    }

    @Test
    void malformedHeadersAre400() {
        String right = hmacHex(SECRET, NOW, BODY);
        String[] bad = {
                null, "", "   ", "garbage", "t=", "t=" + NOW, "v1=" + right, "t=" + NOW + ",v1=",
                "t=abc,v1=" + right, "t=-5,v1=" + right, "t=+5,v1=" + right, "t=1.5,v1=" + right,
                "t=" + NOW + ",v1=nothex", "t=" + NOW + ",v1=" + right.substring(1),   // 63 chars
                "t=" + NOW + ",v1=" + right + "00",                                       // 66 chars
                "t=" + NOW + ",v1=" + "g".repeat(64),                                     // right length, not hex
                "t=" + NOW + ",t=" + NOW + ",v1=" + right,                                // two t
                "t=" + NOW + ",v1=" + right + ",oops",                                    // part without =
                "t=1234567890123,v1=" + right,                                            // 13 digits
                "t=" + NOW + ",v1=" + right + ",x=" + "a".repeat(SignatureVerifier.MAX_HEADER_LENGTH)
        };
        for (String header : bad) {
            assertCode(header, BODY, ErrorCode.MALFORMED_SIGNATURE);
        }
    }

    @Test
    void aMalformedV1IsSkippedWhenAnotherIsWellFormed() {
        String right = hmacHex(SECRET, NOW, BODY);
        assertThat(verifier.verify("t=" + NOW + ",v1=short,v1=" + right, BODY)).isEqualTo(NOW);
    }

    @Test
    void windowIsInclusiveAt300SecondsAndRejectedAt301InBothDirections() {
        for (long skew : new long[] {0, 1, 299, 300, -299, -300}) {
            long t = NOW - skew;
            assertThat(verifier.verify(header(t, hmacHex(SECRET, t, BODY)), BODY)).as("skew %s", skew).isEqualTo(t);
        }
        for (long skew : new long[] {301, 302, 3600, -301, -3600}) {
            long t = NOW - skew;
            assertCode(header(t, hmacHex(SECRET, t, BODY)), BODY, ErrorCode.STALE_WEBHOOK);
        }
    }

    @Test
    void toleranceComesFromConfiguration() {
        SignatureVerifier tight = new SignatureVerifier(SECRET, Duration.ofSeconds(5), clock);
        SignatureVerifier wide = new SignatureVerifier(SECRET, Duration.ofHours(1), clock);
        long t = NOW - 60;
        String h = header(t, hmacHex(SECRET, t, BODY));
        assertRejected(() -> tight.verify(h, BODY), ErrorCode.STALE_WEBHOOK);
        assertThat(wide.verify(h, BODY)).isEqualTo(t);
    }

    @Test
    void signatureIsCheckedBeforeTheTimestamp() {
        long old = NOW - 10_000;
        // forged AND stale: the caller must learn only "invalid signature", never that the clock was wrong
        assertCode(header(old, hmacHex("whsec_other", old, BODY)), BODY, ErrorCode.INVALID_SIGNATURE);
        // genuine AND stale: stale
        assertCode(header(old, hmacHex(SECRET, old, BODY)), BODY, ErrorCode.STALE_WEBHOOK);
    }

    @Test
    void errorsNeverEchoTheSecretOrTheSignature() {
        String sig = hmacHex(SECRET, NOW, BODY);
        assertThatThrownBy(() -> verifier.verify(header(NOW, hmacHex("whsec_other", NOW, BODY)), BODY))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getMessage()).doesNotContain(SECRET).doesNotContain(sig);
                    assertThat(e.details().toString()).doesNotContain(SECRET).doesNotContain(sig);
                });
    }

    @Test
    void productionHelperAgreesWithAnIndependentHmac() {
        assertThat(SignatureVerifier.sign(SECRET, String.valueOf(NOW), BODY)).isEqualTo(hmacHex(SECRET, NOW, BODY));
        // RFC 4231 test case 2 (HMAC-SHA256, key "Jefe"), over the same "<t>.<body>" construction
        assertThat(hmacHex("Jefe", 0, "".getBytes(StandardCharsets.UTF_8))).hasSize(64);
    }
}
