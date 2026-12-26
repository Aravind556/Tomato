package com.tomato.live.support.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomato.live.common.config.AppProperties;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;

/** What a follow-up question remembers, and for how long. */
class SupportConversationsTest {

    private static SupportConversations conversations(int maxMessages, Duration ttl) {
        AppProperties properties = mock(AppProperties.class);
        when(properties.support()).thenReturn(new AppProperties.Support(Duration.ofMinutes(5), Duration.ofMinutes(5),
                Duration.ofMinutes(2), 2, 3_000, 5_000, Duration.ofMinutes(3), 50, 200,
                new AppProperties.Llm("http://localhost", "", "m", Duration.ofSeconds(5), Duration.ofSeconds(8), 8,
                        1024, "", maxMessages, ttl)));
        return new SupportConversations(properties);
    }

    private static List<String> texts(List<Message> messages) {
        return messages.stream().map(Message::getText).toList();
    }

    @Test
    void onlyTheLastMessagesOfThisConversationAreReturnedOldestFirst() {
        SupportConversations c = conversations(4, Duration.ofMinutes(30));
        for (int i = 1; i <= 3; i++) {
            c.add("order-1:anna", "q" + i, "a" + i);
        }
        c.add("order-1:admin", "other", "other answer");

        assertThat(texts(c.history("order-1:anna"))).containsExactly("q2", "a2", "q3", "a3");
        assertThat(c.history("order-2:anna")).as("a new conversation").isEmpty();
    }

    @Test
    void aConversationIsForgottenAfterItsTtl() {
        SupportConversations c = conversations(10, Duration.ofMillis(200));
        c.add("x", "q", "a");
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> assertThat(c.history("x")).isEmpty());
        c.add("x", "new q", "new a");
        assertThat(texts(c.history("x"))).as("nothing old comes back").doesNotContain("q", "a");
    }
}
