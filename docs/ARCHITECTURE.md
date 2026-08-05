# 백엔드 아키텍처

## 1. 설계 방향

갈래말래 백엔드는 하나의 Spring Boot 애플리케이션으로 배포하되 책임을 모듈별로 분리한 모듈러 모놀리스입니다.

- `core`가 비즈니스 정책과 Port를 소유합니다.
- `api`, `storage`, `client`, `mq`가 Core의 Port를 구현하거나 호출합니다.
- 진행 중 투표처럼 수명이 짧고 동시 변경이 많은 데이터는 Redis가 담당합니다.
- 사용자·그룹·최종 투표 결과처럼 장기 보관할 데이터는 MySQL이 담당합니다.
- 외부 API가 포함된 지연 작업은 RabbitMQ consumer로 분리합니다.
- 실시간 메시지는 상태의 원본이 아니라 변경 알림으로만 사용합니다.

## 2. 모듈 의존 구조

```mermaid
flowchart TB
    subgraph Entry[Entry]
        API[api]
    end

    subgraph Domain[Business]
        CORE[core]
    end

    subgraph Adapters[Adapters]
        DB[storage:db]
        REDIS[storage:redis]
        CLIENT[client]
        MQ[mq]
    end

    API --> CORE
    API --> DB
    API --> REDIS
    API --> CLIENT
    API --> MQ
    DB --> CORE
    REDIS --> CORE
    CLIENT --> CORE
    MQ --> CORE
```

| 모듈 | 책임 | 대표 구현 |
|---|---|---|
| `api` | REST, 입력 검증, JWT 인증, STOMP 인증·인가, Scheduler | `SecurityConfig`, `VoteStompAuthenticationInterceptor` |
| `core` | 도메인 모델, 유스케이스, 상태 전이, Port | `MenuVoteFinalizationService`, `RecommendationService` |
| `storage:db` | JPA·QueryDSL 영속성 Adapter | `VoteSessionRepositoryImpl`, `RecommendationRepositoryImpl` |
| `storage:redis` | 투표·초대·토큰 상태 Adapter | `RedisMenuVoteRepository`, `RedisFinalMenuVoteRepository` |
| `client` | OpenAI·Kakao 외부 API Adapter | `OpenAiMenuCurationAdapter`, `KakaoMapSearchAdapter` |
| `mq` | RabbitMQ topology, publisher, consumer, Inbox | `RabbitEventPublisher`, `InboxEventConsumer` |

## 3. 핵심 사용자 흐름

```mermaid
sequenceDiagram
    actor Owner as 방장
    actor Member as 그룹원
    participant API
    participant Core
    participant MQ as RabbitMQ
    participant AI as OpenAI
    participant Redis
    participant DB as MySQL
    participant WS as STOMP

    Owner->>API: 투표 세션 생성 및 추천 시작
    API->>Core: 상태·권한 검증
    Core->>DB: MENU_RECOMMENDING 전이
    Core-->>MQ: 추천 작업 이벤트 발행
    MQ->>Core: 추천 consumer 실행
    Core->>DB: 알레르기·선호·최근 이력 조회
    Core->>Core: hard filter + 점수화
    Core->>AI: 허용 후보 큐레이션
    AI-->>Core: 추천 순서·설명
    Core->>Core: whitelist 검증/fallback
    Core->>DB: 후보 저장, MENU_VOTING 전이
    Core->>Redis: 투표 초기화

    loop 후보별 투표
        Member->>API: 갈래 / 애매하긴해 / 말래
        API->>Core: 그룹 멤버 권한 검증
        Core->>Redis: Lua 원자 집계
        Core-->>WS: commit 후 변경 알림
    end

    Core->>Redis: 투표 마감 + 집계 snapshot
    Core->>DB: 최종 결과 저장
    Core-->>WS: 마감 알림
```

## 4. 데이터 소유권

| 데이터 | 저장소 | 이유 |
|---|---|---|
| 사용자, 그룹, 멤버십 | MySQL | 관계 무결성과 장기 보관 |
| 투표 세션, 후보, 최종 결과 | MySQL | 업무 상태와 지난 기록 복구 |
| 진행 중 후보별 선택·집계 | Redis Hash | 높은 쓰기 빈도와 Lua 원자 처리 |
| 마감 대상 조회 | Redis Sorted Set/DB 조회 | 마감 시각 기준 탐색 |
| 초대 코드 | Redis TTL | 단기 데이터 자동 만료 |
| Access Token `jti` blacklist | Redis TTL | 토큰 잔여 수명만 보관 |
| Inbox 처리 이력 | MySQL | 비즈니스 DB 변경과 같은 트랜잭션 |

진행 중 투표는 Redis에, 종료 결과는 MySQL에 두어 쓰기 특성과 보관 수명을 분리했습니다.

## 5. 투표 정합성 경계

### 제출

`RedisMenuVoteRepository`의 Lua Script가 한 요청에서 다음 불변식을 지킵니다.

1. `OPEN` 상태인지 확인
2. Redis 서버 시간으로 deadline 확인
3. 후보가 현재 세션에 속하는지 확인
4. 이전 선택이 있으면 기존 카운트 차감
5. 새 선택과 카운트 반영
6. 변경된 집계 반환

### 마감

1. 세션 DB 행을 잠가 자동·수동 마감 중복 실행을 직렬화합니다.
2. Redis Lua로 제출을 차단하고 고정된 집계 snapshot을 얻습니다.
3. snapshot과 DB 후보 집합을 대조한 뒤 결과를 저장합니다.
4. DB commit 이후 STOMP 이벤트를 발행하고 Redis snapshot을 삭제합니다.
5. DB 저장이 실패하면 닫힌 Redis snapshot을 보존해 재시도할 수 있습니다.

Redis와 MySQL은 하나의 분산 트랜잭션이 아닙니다. 따라서 닫힌 snapshot 보존과 after-commit 정리로 실패 복구 가능성을 확보했습니다.

## 6. 인증과 WebSocket 인가

```mermaid
sequenceDiagram
    participant Browser
    participant STOMP
    participant JWT
    participant Redis
    participant Core

    Browser->>STOMP: CONNECT Authorization: Bearer accessToken
    STOMP->>JWT: 서명·만료·token type 검증
    STOMP->>Redis: jti blacklist 확인
    STOMP->>Core: 사용자 상태 확인
    STOMP-->>Browser: CONNECTED + Principal(userId)

    Browser->>STOMP: SUBSCRIBE /topic/vote-sessions/{id}
    STOMP->>Core: 세션 그룹의 ACTIVE 멤버인지 확인
    Core-->>STOMP: 허용/거부

    Browser->>STOMP: SEND /topic/...
    STOMP-->>Browser: 거부
```

- HTTP와 STOMP CONNECT 모두 Access Token blacklist를 확인합니다.
- STOMP 인증과 세션별 구독 인가를 분리합니다.
- 로그아웃 또는 만료된 `jti`와 연결된 WebSocket session을 인스턴스 내 registry에서 종료합니다.
- 현재 registry는 단일 인스턴스 범위입니다.

## 7. 비동기 처리 경계

추천 consumer는 `InboxEventConsumer`를 사용합니다.

```text
message 수신
→ eventId 처리 이력 insert 시도
→ 최초 eventId만 추천 생성과 DB 변경
→ 처리 이력 + 추천 결과를 한 DB transaction으로 commit
→ 성공 후 broker ACK
```

보장하는 것:
- 같은 eventId의 중복 DB 반영 방지
- 처리 실패 시 이력과 업무 결과 함께 rollback
- broker 재전달 시 재처리 가능

보장하지 않는 것:
- 외부 OpenAI 호출의 물리적인 exactly-once
- DB commit과 RabbitMQ publish 사이의 원자성
- 여러 서버의 WebSocket fan-out

## 8. 복구 기준

WebSocket은 유실 가능한 hint입니다. 클라이언트는 연결 직후 또는 이벤트 누락이 의심될 때 REST 상태 API를 호출합니다.

`VoteCurrentStateService`는 다음 데이터를 조합합니다.

- MySQL: 세션 상태, 후보, 최종 선택
- Redis: 진행 중 1차 투표 상태·deadline·집계
- Redis: 최종 후보 투표 상태·집계

따라서 UI 복구 기준은 마지막으로 받은 STOMP 메시지가 아니라 서버가 반환한 현재 snapshot입니다.
