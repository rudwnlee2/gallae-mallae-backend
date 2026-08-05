package com.gm.api.websocket;

import java.util.UUID;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

/** 로그아웃·권한 취소가 현재 인스턴스의 기존 WebSocket 연결에도 즉시 반영되게 한다. */
@Component
@RequiredArgsConstructor
public class WebSocketSessionRevoker {

    private final WebSocketSessionRegistry sessionRegistry;

    public void revokeByTokenId(String tokenId) {
        sessionRegistry.revokeByTokenId(tokenId);
    }

    public void revokeByUserId(UUID userId) {
        sessionRegistry.revokeByUserId(userId);
    }
}
