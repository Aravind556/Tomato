package com.tomato.live.payments.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.error.ErrorResponseWriter;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The body cap of the public webhook: boundary, declared vs chunked, scoping, bounded reading. */
class WebhookBodyLimitFilterTest {

    private static final int CAP = 100;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final WebhookBodyLimitFilter filter = new WebhookBodyLimitFilter(CAP, new ErrorResponseWriter(mapper));

    private static MockHttpServletRequest post(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setServletPath(path);
        return request;
    }

    /** A request that declares no Content-Length (chunked) and serves {@code source}. */
    private static MockHttpServletRequest chunked(InputStream source) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", WebhookBodyLimitFilter.PATH) {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override
                    public int read() throws IOException {
                        return source.read();
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        return source.read(b, off, len);
                    }

                    @Override
                    public boolean isFinished() {
                        return false;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener listener) {
                    }
                };
            }
        };
        request.setServletPath(WebhookBodyLimitFilter.PATH);
        return request;
    }

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        java.util.Arrays.fill(b, (byte) 'a');
        return b;
    }

    private void assertRefused(MockHttpServletResponse response, MockFilterChain chain) throws Exception {
        assertThat(chain.getRequest()).as("the chain must not run").isNull();
        assertThat(response.getStatus()).isEqualTo(400);
        JsonNode error = mapper.readTree(response.getContentAsString()).get("error");
        assertThat(error.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.get("message").asString()).contains(String.valueOf(CAP)).doesNotContain("aaaa");
        assertThat(error.get("details").get("max_body_bytes").asInt()).isEqualTo(CAP);
    }

    @Test
    void aDeclaredLengthOverTheCapIsRefusedWithoutReadingTheBody() throws Exception {
        MockHttpServletRequest request = post(WebhookBodyLimitFilter.PATH);
        request.setContent(bytes(CAP + 1)); // MockHttpServletRequest declares content.length
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertRefused(response, chain);
    }

    @Test
    void aDeclaredLengthExactlyAtTheCapPassesUntouched() throws Exception {
        MockHttpServletRequest request = post(WebhookBodyLimitFilter.PATH);
        request.setContent(bytes(CAP));
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isSameAs(request);
    }

    @Test
    void aChunkedBodyAtTheCapIsReplayedByteForByteThroughStreamAndReader() throws Exception {
        byte[] body = bytes(CAP);
        for (boolean useReader : new boolean[] {false, true}) {
            AtomicReference<byte[]> seen = new AtomicReference<>();
            MockFilterChain chain = new MockFilterChain(new jakarta.servlet.http.HttpServlet() {
                @Override
                protected void service(jakarta.servlet.http.HttpServletRequest req,
                                       jakarta.servlet.http.HttpServletResponse res) throws IOException {
                    seen.set(useReader ? req.getReader().readLine().getBytes(StandardCharsets.UTF_8)
                            : req.getInputStream().readAllBytes());
                }
            });

            filter.doFilter(chunked(new ByteArrayInputStream(body)), new MockHttpServletResponse(), chain);

            assertThat(seen.get()).isEqualTo(body);
        }
    }

    @Test
    void aChunkedBodyOverTheCapIsRefusedAndNeverReadBeyondCapPlusOne() throws Exception {
        AtomicInteger consumed = new AtomicInteger();
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                consumed.incrementAndGet();
                return 'a';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                consumed.addAndGet(len);
                java.util.Arrays.fill(b, off, off + len, (byte) 'a');
                return len;
            }
        };
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(chunked(endless), response, chain);

        assertRefused(response, chain);
        assertThat(consumed.get()).isEqualTo(CAP + 1);
    }

    @Test
    void anEmptyChunkedBodyPasses() throws Exception {
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(chunked(new ByteArrayInputStream(new byte[0])), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void theCapAppliesWhateverTheContentType() throws Exception {
        for (String type : new String[] {"application/json", "text/plain", "application/x-www-form-urlencoded",
                "multipart/form-data; boundary=x", "application/octet-stream", null}) {
            MockHttpServletRequest request = post(WebhookBodyLimitFilter.PATH);
            request.setContentType(type);
            request.setContent(bytes(CAP + 1));
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();

            filter.doFilter(request, response, chain);

            assertRefused(response, chain);
        }
    }

    @Test
    void otherRoutesAndMethodsAreNotTouched() throws Exception {
        for (MockHttpServletRequest request : new MockHttpServletRequest[] {
                post("/api/orders"), post("/api/payments/webhook/x"), post("/api/payments")}) {
            request.setContent(bytes(CAP * 10));
            MockFilterChain chain = new MockFilterChain();

            filter.doFilter(request, new MockHttpServletResponse(), chain);

            assertThat(chain.getRequest()).isSameAs(request);
        }
        MockHttpServletRequest get = new MockHttpServletRequest("GET", WebhookBodyLimitFilter.PATH);
        get.setServletPath(WebhookBodyLimitFilter.PATH);
        get.setContent(bytes(CAP * 10));
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(get, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isSameAs(get);
    }

    @Test
    void readAtMostNeverReadsMoreThanMaxPlusOne() throws IOException {
        assertThat(WebhookBodyLimitFilter.readAtMost(new ByteArrayInputStream(bytes(5)), 5)).hasSize(5);
        assertThat(WebhookBodyLimitFilter.readAtMost(new ByteArrayInputStream(bytes(6)), 5)).isNull();
        assertThat(WebhookBodyLimitFilter.readAtMost(new ByteArrayInputStream(new byte[0]), 5)).isEmpty();
        ByteArrayInputStream in = new ByteArrayInputStream(bytes(1000));
        assertThat(WebhookBodyLimitFilter.readAtMost(in, 5)).isNull();
        assertThat(in.available()).isEqualTo(1000 - 6);
    }

    @Test
    void theCapMustBePositive() {
        assertThatThrownBy(() -> new WebhookBodyLimitFilter(0, new ErrorResponseWriter(mapper)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new com.tomato.live.common.config.AppProperties.Webhook("s", null, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("WEBHOOK_MAX_BODY_BYTES");
        assertThat(new com.tomato.live.common.config.AppProperties.Webhook("s", null, 65536).maxBodyBytes())
                .isEqualTo(65536);
    }

}
