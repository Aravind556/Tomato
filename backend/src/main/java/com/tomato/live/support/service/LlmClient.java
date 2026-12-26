package com.tomato.live.support.service;

import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.RateLimitException;
import com.tomato.live.common.config.AppProperties;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

/**
 * Spring AI's {@code ChatClient} on an OpenAI-compatible API (Groq by default, {@link AppProperties.Llm}), with limits:
 * a timeout per HTTP call, a time budget per question, a number of tool calls, no automatic retries, and a pause after
 * 429. Never called inside a transaction. Every failure is an {@link LlmException}; the caller then answers from the
 * template.
 */
@Component
public class LlmClient {

    /** No usable answer; the message is a short code for the log (never the key, the question or the response). */
    public static class LlmException extends RuntimeException {
        LlmException(String code) {
            super(code);
        }
    }

    private static final Duration DEFAULT_PAUSE = Duration.ofMinutes(1);
    private static final Duration MAX_PAUSE = Duration.ofMinutes(10);

    private final AppProperties.Llm config;
    private final ChatClient chat; // null without a key
    private final AtomicLong pausedUntilMs = new AtomicLong();

    public LlmClient(AppProperties properties) {
        this.config = properties.support().llm();
        this.chat = config.enabled() ? build(config) : null;
    }

    private static ChatClient build(AppProperties.Llm config) {
        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder();
        options.baseUrl(config.baseUrl());
        options.apiKey(config.apiKey());
        options.model(config.model());
        options.temperature(0.2);
        options.maxCompletionTokens(config.maxTokens());
        options.timeout(config.timeout());
        options.maxRetries(0); // a retry would spend the quota and the customer's time; the template answers instead
        options.replayReasoningContent(false);
        if (config.reasoningEffort() != null && !config.reasoningEffort().isBlank()) {
            options.reasoningEffort(config.reasoningEffort());
        }
        ToolCallingManager tools = ToolCallingManager.builder().maxTotalToolCalls(config.maxToolCalls()).build();
        return ChatClient.builder(OpenAiChatModel.builder().options(options.build()).build())
                .defaultAdvisors(ToolCallingAdvisor.builder().toolCallingManager(tools).build())
                .build();
    }

    public boolean enabled() {
        return chat != null;
    }

    /**
     * Asks the model; Spring AI runs the tools it requests until it answers in text.
     *
     * @param history earlier messages of this conversation, oldest first
     * @param tools   object with {@code @Tool} methods
     */
    public String ask(String system, List<Message> history, String question, Object tools) {
        if (System.currentTimeMillis() < pausedUntilMs.get()) {
            throw new LlmException("QUOTA_PAUSE"); // the provider told us to wait: do not spend time on a sure refusal
        }
        try {
            ChatResponse response = chat.prompt().system(system).messages(history).user(question).tools(tools)
                    .advisors(new TimeBudget(System.nanoTime() + config.budget().toNanos())).call()
                    .chatResponse();
            if (response == null || response.getResult() == null) {
                throw new LlmException("EMPTY");
            }
            String finish = response.getResult().getMetadata().getFinishReason();
            if ("length".equalsIgnoreCase(finish) || "content_filter".equalsIgnoreCase(finish)) {
                throw new LlmException("TRUNCATED"); // cut off, maybe in the middle of a sentence
            }
            String text = response.getResult().getOutput().getText();
            return text == null ? "" : text.trim();
        } catch (LlmException e) {
            throw e;
        } catch (RateLimitException e) {
            pause(e.headers().values("retry-after"));
            throw new LlmException("HTTP_429");
        } catch (OpenAIServiceException e) {
            throw new LlmException("HTTP_" + e.statusCode());
        } catch (OpenAIIoException e) {
            throw new LlmException("UNREACHABLE"); // refused, DNS, timeout
        } catch (RuntimeException e) {
            // e.g. an unknown tool name or a malformed response; the message may quote the model, so only the type
            throw new LlmException(e.getClass().getSimpleName());
        }
    }

    /** Runs before every model call of one question, inside the tool loop, which has no time limit of its own. */
    private record TimeBudget(long deadlineNanos) implements CallAdvisor {

        @Override
        public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
            if (System.nanoTime() - deadlineNanos > 0) {
                throw new LlmException("BUDGET_EXCEEDED");
            }
            return chain.nextCall(request);
        }

        @Override
        public String getName() {
            return "time budget";
        }

        @Override
        public int getOrder() {
            return ToolCallingAdvisor.DEFAULT_ORDER + 1; // after the tool advisor = inside its loop
        }
    }

    private void pause(List<String> retryAfter) {
        Duration wait = DEFAULT_PAUSE;
        if (!retryAfter.isEmpty()) {
            try {
                wait = Duration.ofMillis((long) (Double.parseDouble(retryAfter.getFirst().trim()) * 1000));
            } catch (NumberFormatException e) {
                wait = DEFAULT_PAUSE; // an HTTP date
            }
        }
        pausedUntilMs.set(System.currentTimeMillis() + Math.clamp(wait.toMillis(), 1_000, MAX_PAUSE.toMillis()));
    }
}
