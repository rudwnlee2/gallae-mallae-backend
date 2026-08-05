package com.gm.api.websocket;

import java.time.Instant;

import lombok.RequiredArgsConstructor;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Access Token 만료 뒤 최대 30초 안에 남아 있는 WebSocket 연결을 종료한다. */
@Component
@RequiredArgsConstructor
public class ExpiredWebSocketSessionCloser {

    private final WebSocketSessionRegistry sessionRegistry;

    @Scheduled(fixedDelayString = "${gm.websocket.expiration-check-interval:PT30S}")
    public void closeExpiredSessions() {
        sessionRegistry.closeExpired(Instant.now());
    }
}
