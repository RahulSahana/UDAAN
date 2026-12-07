package com.example.demoFde_01.chat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;

@Service
public class SessionHistoryStore {

    private static final int MAX_SESSIONS = 100;
    private static final int MAX_MESSAGES_PER_SESSION = 12;

    private static final class SessionState {
        private final List<Message> messages = new ArrayList<>();
    }

    private final Map<String, SessionState> sessions = Collections.synchronizedMap(
            new LinkedHashMap<String, SessionState>(MAX_SESSIONS, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SessionState> eldest) {
                    return size() > MAX_SESSIONS;
                }
            }
    );

    public List<Message> snapshot(String sessionId) {
        SessionState state;
        synchronized (sessions) {
            state = sessions.get(sessionId);
        }
        if (state == null) {
            return List.of();
        }
        synchronized (state) {
            return new ArrayList<>(state.messages);
        }
    }

    public void appendTurn(String sessionId, Message userMessage, Message assistantMessage) {
        SessionState state;
        synchronized (sessions) {
            state = sessions.computeIfAbsent(sessionId, ignored -> new SessionState());
        }
        synchronized (state) {
            state.messages.add(userMessage);
            if (assistantMessage != null) {
                state.messages.add(assistantMessage);
            }
            while (state.messages.size() > MAX_MESSAGES_PER_SESSION) {
                state.messages.remove(0);
            }
        }
    }

    public void reset(String sessionId) {
        synchronized (sessions) {
            sessions.remove(sessionId);
        }
    }
}
