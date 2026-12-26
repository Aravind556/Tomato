package com.tomato.live.support.service;

import com.tomato.live.common.config.AppProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.stereotype.Component;

/**
 * The recent questions and answers of each support conversation, for follow-up questions (Spring AI session memory).
 * Kept in this server's memory and dropped some time after the last message: losing one on a restart only means that a
 * follow-up is answered without its context. Tool results are never stored, so an old status cannot return as a fact.
 */
@Component
public class SupportConversations {

    private final SessionRepository store = InMemorySessionRepository.builder().build();
    private final SessionService sessions = DefaultSessionService.builder().sessionRepository(store).build();
    private final int maxMessages;
    private final Duration ttl;

    public SupportConversations(AppProperties properties) {
        this.maxMessages = properties.support().llm().memoryMessages();
        this.ttl = properties.support().llm().memoryTtl();
    }

    /** The last messages of the conversation, oldest first; empty for a new or expired one. */
    public List<Message> history(String conversation) {
        sessions.deleteExpiredSessions(Instant.now());
        return sessions.getEvents(conversation, EventFilter.lastN(maxMessages)).stream()
                .filter(SessionEvent::hasMessage).map(SessionEvent::getMessage).toList();
    }

    /** Remembers one question and the answer that was really sent, and restarts the conversation's expiry. One at a time, so pairs stay together. */
    public synchronized void add(String conversation, String question, String answer) {
        store.save(Session.builder().id(conversation).expiresAt(Instant.now().plus(ttl)).build()); // creates or extends
        sessions.appendMessage(conversation, new UserMessage(question));
        sessions.appendMessage(conversation, new AssistantMessage(answer));
    }
}
