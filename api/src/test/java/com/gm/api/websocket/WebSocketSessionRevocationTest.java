package com.gm.api.websocket;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketSessionRevocationTest {

    @Test
    void revokeByTokenId_closesOnlyTheMatchingSession() throws Exception {
        WebSocketSessionRegistry registry = new WebSocketSessionRegistry();
        WebSocketSession revokedSession = session("revoked");
        WebSocketSession retainedSession = session("retained");
        registry.attach(revokedSession);
        registry.attach(retainedSession);
        registry.register("revoked", UUID.randomUUID(), "revoked-jti", Instant.now().plusSeconds(60));
        registry.register("retained", UUID.randomUUID(), "retained-jti", Instant.now().plusSeconds(60));

        new WebSocketSessionRevoker(registry).revokeByTokenId("revoked-jti");

        verify(revokedSession).close(CloseStatus.POLICY_VIOLATION);
        verify(retainedSession, never()).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    void closeExpired_closesOnlyExpiredSessions() throws Exception {
        WebSocketSessionRegistry registry = new WebSocketSessionRegistry();
        WebSocketSession expiredSession = session("expired");
        WebSocketSession activeSession = session("active");
        registry.attach(expiredSession);
        registry.attach(activeSession);
        registry.register("expired", UUID.randomUUID(), "expired-jti", Instant.parse("2026-07-31T00:00:00Z"));
        registry.register("active", UUID.randomUUID(), "active-jti", Instant.parse("2026-08-01T00:00:00Z"));

        registry.closeExpired(Instant.parse("2026-07-31T00:00:01Z"));

        verify(expiredSession).close(CloseStatus.POLICY_VIOLATION);
        verify(activeSession, never()).close(CloseStatus.POLICY_VIOLATION);
    }

    private WebSocketSession session(String id) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        return session;
    }
}
