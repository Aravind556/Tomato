package com.tomato.live.support.service;

import static com.tomato.live.support.service.FactsFixture.facts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.tomato.live.common.config.AppProperties;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.support.service.LlmClient.LlmException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The limits around the LLM call, against a local server that speaks the OpenAI format (no Spring context, no real
 * provider): every failure must become an {@link LlmException} so that the customer gets the template answer.
 */
class LlmClientTest {

    private record Reply(int status, Map<String, String> headers, String body) {
    }

    private interface Provider {
        Reply reply() throws Exception;
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    private static final Duration BUDGET = Duration.ofSeconds(8);

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch testOver = new CountDownLatch(1);
    private final OrderTools tools = new OrderTools(facts(OrderStatus.ACCEPTED, false, null, null));
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private volatile Provider provider = () -> text("ok");
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads); // a call that timed out must not block the next one
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Reply reply;
            try {
                reply = provider.reply();
            } catch (Exception e) {
                throw new IOException(e);
            }
            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            reply.headers().forEach(exchange.getResponseHeaders()::add);
            exchange.sendResponseHeaders(reply.status(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        testOver.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    private static Reply completion(String finish, String message) {
        return new Reply(200, Map.of(), "{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1700000000,"
                + "\"model\":\"fake\",\"choices\":[{\"index\":0,\"finish_reason\":\"" + finish + "\",\"message\":"
                + message + "}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}");
    }

    private static Reply text(String text) {
        return completion("stop", "{\"role\":\"assistant\",\"content\":\"" + text + "\"}");
    }

    private static Reply toolCall(String name) {
        return completion("tool_calls", "{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"call_1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"" + name + "\",\"arguments\":\"{}\"}}]}");
    }

    private static Reply error(int status, Map<String, String> headers) {
        return new Reply(status, headers, "{\"error\":{\"message\":\"no\",\"type\":\"x\"}}");
    }

    private LlmClient client(Duration timeout, Duration budget, int maxToolCalls) {
        return client(server.getAddress().getPort(), timeout, budget, maxToolCalls);
    }

    private static LlmClient client(int port, Duration timeout, Duration budget, int maxToolCalls) {
        AppProperties properties = mock(AppProperties.class);
        when(properties.support()).thenReturn(new AppProperties.Support(Duration.ofMinutes(5), Duration.ofMinutes(5),
                Duration.ofMinutes(2), 2, 3_000, 5_000, Duration.ofMinutes(3), 50, 200,
                new AppProperties.Llm("http://127.0.0.1:" + port + "/v1", "test-key", "fake", timeout, budget,
                        maxToolCalls, 1024, "low", 10, Duration.ofMinutes(30))));
        return new LlmClient(properties);
    }

    private String failure(LlmClient client) {
        LlmException e = catchThrowableOfType(LlmException.class, () -> client.ask("system", List.of(), "q", tools));
        assertThat(e).as("an LlmException").isNotNull();
        return e.getMessage();
    }

    // ---------------------------------------------------------------- the request

    @Test
    void theRequestCarriesPromptHistoryQuestionAndToolsWithoutArguments() {
        String question = "Where is {order}? \"now\" <b>${x}</b>"; // must not be read as a template
        String answer = client(TIMEOUT, BUDGET, 8).ask("the rules", List.of(new UserMessage("first question"),
                new AssistantMessage("first answer")), question, tools);

        assertThat(answer).isEqualTo("ok");
        JsonNode sent = JsonMapper.builder().build().readTree(requests.getFirst());
        assertThat(sent.get("model").asString()).isEqualTo("fake");
        assertThat(sent.get("reasoning_effort").asString()).isEqualTo("low");
        assertThat(sent.get("max_completion_tokens").asInt()).isEqualTo(1024);
        assertThat(sent.get("messages").valueStream().map(m -> m.get("role").asString()))
                .containsExactly("system", "user", "assistant", "user");
        assertThat(sent.get("messages").get(3).get("content").asString()).isEqualTo(question);
        assertThat(sent.get("tools").valueStream().map(t -> t.get("function").get("name").asString()))
                .containsExactlyInAnyOrder("get_order_status", "get_order_timeline", "get_rider_location_and_eta",
                        "get_delay_analysis");
        assertThat(sent.get("tools").valueStream()).as("nothing the model could point at another order")
                .allMatch(t -> t.get("function").path("parameters").path("properties").isEmpty());
    }

    // ---------------------------------------------------------------- quota

    @Test
    void a429PausesTheLlmSoThatTheNextQuestionMakesNoCall() {
        provider = () -> error(429, Map.of("Retry-After", "60"));
        LlmClient client = client(TIMEOUT, BUDGET, 8);

        assertThat(failure(client)).isEqualTo("HTTP_429");
        provider = () -> text("ok");
        assertThat(failure(client)).isEqualTo("QUOTA_PAUSE");
        assertThat(requests).as("no retry and no second call").hasSize(1);
    }

    @Test
    void a429WithADateInsteadOfSecondsStillPauses() {
        provider = () -> error(429, Map.of("Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT"));
        LlmClient client = client(TIMEOUT, BUDGET, 8);
        assertThat(failure(client)).isEqualTo("HTTP_429");
        assertThat(failure(client)).isEqualTo("QUOTA_PAUSE");
    }

    @Test
    void theLlmIsAskedAgainAfterThePause() {
        provider = () -> error(429, Map.of("Retry-After", "0")); // the shortest pause is 1 s
        LlmClient client = client(TIMEOUT, BUDGET, 8);
        assertThat(failure(client)).isEqualTo("HTTP_429");
        provider = () -> text("ok");

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).ignoreExceptions()
                .until(() -> "ok".equals(client.ask("system", List.of(), "q", tools)));
        assertThat(requests).hasSize(2);
    }

    // ---------------------------------------------------------------- failures

    @Test
    void aSilentLlmTimesOutAndIsNotRetried() {
        provider = () -> {
            testOver.await();
            return text("too late");
        };
        long started = System.nanoTime();
        assertThat(failure(client(Duration.ofMillis(300), BUDGET, 8))).isEqualTo("UNREACHABLE");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(BUDGET);
        assertThat(requests).hasSizeLessThanOrEqualTo(1);
    }

    @Test
    void aStoppedLlmIsUnreachable() {
        int port = server.getAddress().getPort();
        server.stop(0);
        assertThat(failure(client(port, TIMEOUT, BUDGET, 8))).isEqualTo("UNREACHABLE");
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 404, 500, 503})
    void anErrorStatusIsNotRetriedAndDoesNotPause(int status) {
        provider = () -> error(status, Map.of());
        LlmClient client = client(TIMEOUT, BUDGET, 8);
        assertThat(failure(client)).isEqualTo("HTTP_" + status);
        assertThat(requests).hasSize(1);
        provider = () -> text("ok");
        assertThat(client.ask("system", List.of(), "q", tools)).isEqualTo("ok");
    }

    @Test
    void anUnusableResponseIsAnLlmException() {
        LlmClient client = client(TIMEOUT, BUDGET, 8);
        provider = () -> new Reply(200, Map.of(), "<html>bad gateway</html>");
        assertThat(failure(client)).isNotBlank();
        provider = () -> toolCall("cancel_order"); // a tool that does not exist
        assertThat(failure(client)).isNotBlank();
        assertThat(tools.calls()).isEmpty();
    }

    @Test
    void anAnswerCutOffAtTheTokenLimitIsNotUsed() {
        provider = () -> completion("length", "{\"role\":\"assistant\",\"content\":\"Your order is ACCEPTED and\"}");
        assertThat(failure(client(TIMEOUT, BUDGET, 8))).isEqualTo("TRUNCATED");
    }

    // ---------------------------------------------------------------- the tool loop

    @Test
    void aModelThatOnlyCallsToolsIsStoppedAndTheResultIsRefused() {
        provider = () -> toolCall("get_order_status");
        String text = client(TIMEOUT, BUDGET, 3).ask("system", List.of(), "q", tools);

        assertThat(tools.calls()).hasSize(3);
        assertThat(requests).as("the 4th answer asks for one tool call too many").hasSize(4);
        OrderFacts facts = facts(OrderStatus.ACCEPTED, false, null, null);
        assertThat(new GroundingGuard().violation(text, facts, OrderTools.allResults(facts).toString()))
                .as("the framework's message must not reach the customer: %s", text).isPresent();
    }

    @Test
    void noFurtherCallIsStartedAfterTheTimeBudget() {
        provider = () -> {
            testOver.await(150, TimeUnit.MILLISECONDS); // each answer takes 150 ms
            return toolCall("get_order_status");
        };
        assertThat(failure(client(TIMEOUT, Duration.ofMillis(200), 20))).isEqualTo("BUDGET_EXCEEDED");
        assertThat(requests).hasSizeLessThanOrEqualTo(2);
    }
}
