package com.gm.api.websocket;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

/** 현재 API 인스턴스에 연결된 WebSocket과 인증된 Access Token을 연결한다. */
@Slf4j
@Component
public class WebSocketSessionRegistry {

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();

    public void attach(WebSocketSession session) {
        sessions.put(session.getId(), session);
    }

    public void register(String sessionId, UUID userId, String tokenId, Instant expiration) {
        connections.put(sessionId, new Connection(userId, tokenId, expiration));
    }

    public void remove(String sessionId) {
        sessions.remove(sessionId);
        connections.remove(sessionId);
    }

    public void revokeByTokenId(String tokenId) {
        closeMatching(connection -> connection.tokenId().equals(tokenId));
    }

    public void revokeByUserId(UUID userId) {
        closeMatching(connection -> connection.userId().equals(userId));
    }

    public void closeExpired(Instant now) {
        closeMatching(connection -> !connection.expiration().isAfter(now));
    }

    private void closeMatching(java.util.function.Predicate<Connection> condition) {
        connections.forEach((sessionId, connection) -> {
            if (condition.test(connection)) close(sessionId);
        });
    }

    private void close(String sessionId) {
        WebSocketSession session = sessions.remove(sessionId);
        connections.remove(sessionId);
        if (session == null || !session.isOpen()) return;
        try {
            session.close(CloseStatus.POLICY_VIOLATION);
        } catch (IOException exception) {
            log.warn("WebSocket 세션 종료 실패: errorCode={}", exception.getClass().getSimpleName());
        }
    }

    private record Connection(UUID userId, String tokenId, Instant expiration) {
    }
}
