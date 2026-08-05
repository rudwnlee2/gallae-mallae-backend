# 기술적 의사결정

## 1. 진행 중 투표는 Redis, 종료 결과는 MySQL

### 문제

그룹원은 여러 후보에 동시에 투표하고 기존 선택을 바꿀 수 있습니다. 매 요청마다 MySQL 행을 읽고 수정하면 잠금 경합과 유실 업데이트 위험이 커집니다.

### 선택

- 진행 중 선택과 후보별 집계: Redis Hash
- 선택 변경과 집계: Redis Lua Script
- 종료 후 고정된 최종 결과: MySQL

### 이유

- 진행 중 상태는 높은 쓰기 빈도와 짧은 수명을 가집니다.
- Lua는 검증·이전 선택 차감·새 선택 반영을 Redis 내부 한 연산으로 실행합니다.
- 최종 결과만 관계형 DB에 저장하면 지난 기록과 상태 복구가 단순해집니다.

### 트레이드오프

- Redis 장애 또는 TTL 오류가 진행 중 세션에 영향을 줍니다.
- Redis와 MySQL은 하나의 트랜잭션이 아닙니다.
- 이를 완화하기 위해 마감 snapshot을 일정 시간 보존하고 DB commit 뒤에 삭제합니다.

## 2. WebSocket은 명령 채널이 아닌 변경 알림

### 문제

WebSocket 이벤트는 재연결 과정에서 유실될 수 있고, 클라이언트 SEND를 허용하면 서버 전용 이벤트가 위조될 수 있습니다.

### 선택

- 상태 변경: REST
- 변경 알림: STOMP
- 재접속 복구: REST snapshot
- STOMP CONNECT 인증과 SUBSCRIBE 인가 분리
- 클라이언트 SEND 차단

### 이유

명령 경로를 REST로 단일화하면 상태 변경과 오류 응답을 일관되게 처리할 수 있습니다. STOMP는 낮은 지연의 UX를 제공하되 데이터의 진실의 원천이 되지 않습니다.

### 대안

- Polling: 가장 단순하지만 불필요한 요청과 응답 지연이 생깁니다.
- SSE: 현재처럼 서버→브라우저 알림만 필요할 때 더 단순한 선택일 수 있습니다.
- 순수 WebSocket 명령: 양방향 확장성은 있지만 명령 인증·멱등성·복구 계약이 복잡해집니다.

### 트레이드오프

현재 요구사항만 보면 SSE도 충분합니다. STOMP는 기존 구현과 topic 기반 구독 인가를 활용하지만 simple broker는 단일 인스턴스 범위입니다.

## 3. AI보다 서버 안전 규칙 우선

### 문제

알레르기 같은 안전 조건을 비결정적인 AI 판단에 맡길 수 없습니다. 반면 취향·다양성 반영은 규칙만으로 자연스럽게 해결하기 어렵습니다.

### 선택

1. 표준 알레르기와 명시적 제외 메뉴를 hard filter
2. 선호, 카테고리, 최근 선택, 인기도를 점수화
3. 카테고리 편중 완화
4. 허용 후보만 AI에 전달
5. AI 반환을 whitelist로 재검증
6. AI 실패 시 결정론 후보 사용

### 이유

안전 경계는 서버가 보장하고 AI는 제한된 후보 안에서 설명과 순서를 보조합니다. AI가 후보 목록 밖 메뉴를 반환하거나 중복을 반환해도 저장 전에 제거됩니다.

### 트레이드오프

- 비표준 알레르기의 이름 토큰 필터는 성분 DB만큼 정확하지 않습니다.
- 메뉴·알레르기 마스터 데이터의 누락은 필터 누락으로 이어질 수 있습니다.
- AI 호출 이후 DB commit 전에 실패하면 retry 과정에서 외부 호출이 반복될 수 있습니다.

## 4. RabbitMQ Inbox로 중복 DB 처리 방지

### 문제

RabbitMQ는 consumer 장애나 ACK 유실 시 메시지를 재전달할 수 있습니다. 추천 후보를 중복 저장하거나 상태를 다시 전이하면 데이터가 깨질 수 있습니다.

### 선택

DB를 변경하는 consumer는 eventId 처리 이력과 비즈니스 변경을 한 트랜잭션에 묶습니다.

### 이유

- 최초 eventId만 비즈니스 로직 수행
- transaction 실패 시 처리 이력도 rollback
- 성공 후 재전달된 같은 eventId는 업무 로직 생략

### 정확한 보장 범위

Inbox가 보장하는 것은 **동일 eventId당 하나의 commit된 DB 결과**입니다. 외부 API 호출까지 정확히 한 번이라고 말할 수는 없습니다.

### 남은 producer 문제

현재 일부 발행은 DB commit 이후 RabbitMQ에 직접 전송합니다. DB commit 직후 프로세스가 종료되면 업무 상태는 바뀌었지만 메시지가 발행되지 않는 crash gap이 남습니다.

후속 개선은 다음과 같습니다.

```text
업무 변경 + outbox_event 저장을 한 DB transaction으로 commit
→ relay가 미발행 outbox 조회
→ RabbitMQ publisher confirm 확인
→ 발행 완료 표시
```

Outbox도 중복 발행 가능성이 있으므로 consumer Inbox와 함께 사용해야 합니다.

## 5. JWT 로그아웃과 열린 STOMP 연결 철회

### 문제

서명형 Access Token은 로그아웃 뒤에도 만료 전까지 암호학적으로 유효합니다. 이미 열린 WebSocket 연결도 별도 조치 없이는 이벤트를 계속 받을 수 있습니다.

### 선택

- Access Token `jti`를 Redis blacklist에 잔여 TTL만큼 저장
- STOMP CONNECT에서도 blacklist 확인
- `jti ↔ WebSocket session`을 인스턴스 registry에 등록
- 로그아웃·만료 시 해당 session 종료

### 트레이드오프

- HTTP와 CONNECT 인증에 Redis 조회가 추가됩니다.
- session registry는 인스턴스 메모리이므로 다중 서버에서는 공유 broker와 철회 이벤트 전파가 필요합니다.
