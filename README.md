# 갈래말래 Backend

> 여러 사람의 취향과 안전 조건을 반영해 메뉴를 추천하고, 실시간 투표와 주변 식당 검색으로 최종 결정을 돕는 그룹 의사결정 서비스

[시연 영상](docs/assets/demo.mp4) · [발표 자료](docs/assets/presentation.pdf) · [기획안](docs/assets/project-plan.docx) · [아키텍처](docs/ARCHITECTURE.md) · [기술적 의사결정](docs/TECHNICAL_DECISIONS.md) · [검증 결과](docs/VERIFICATION.md)

![갈래말래 ERD](docs/assets/erd.png)

## 프로젝트 소개

갈래말래는 반복되는 “오늘 뭐 먹지?” 문제를 개인 추천이 아닌 **그룹 합의 과정**으로 해결합니다.

1. 네이버 OAuth로 로그인하고 알레르기·선호·비선호 정보를 설정합니다.
2. 그룹원이 입력한 조건을 바탕으로 안전한 메뉴 후보를 추천합니다.
3. 각 후보에 `갈래 / 애매하긴해 / 말래`로 투표합니다.
4. 투표 결과에 따라 재추천, 최종 후보 투표 또는 방장 선택으로 분기합니다.
5. 확정 메뉴와 그룹 위치를 기준으로 주변 식당을 검색하고 최종 장소를 선택합니다.

## 나의 역할

- 5인 팀 프로젝트의 **팀장**
- **투표 도메인** 설계 및 구현 담당
- 진행 중 투표 상태와 집계를 Redis에 보관하고, 투표 종료 후 최종 결과만 MySQL에 저장하는 구조 설계
- 동시 투표·선택 변경·마감 시점의 집계 정합성을 Redis Lua Script로 보강
- REST 상태 변경, STOMP 실시간 알림, REST 상태 복구의 역할 분리

이 저장소는 팀 전체 백엔드 결과물을 담고 있습니다. 개인 담당 범위 외 기능의 기여자는 Git 이력과 [팀 구성](#팀-구성)에 명시했습니다.

## 핵심 기술 과제

### 1. 동시 투표 집계의 원자성

일반적인 읽기-수정-쓰기는 여러 사용자의 요청이 겹칠 때 집계 유실을 만들 수 있습니다. 진행 중 투표는 세션별 Redis Hash에 저장하고, Lua Script 한 번으로 다음 작업을 처리합니다.

- 투표가 열려 있는지와 마감 시각 검증
- 후보가 현재 세션에 속하는지 검증
- 기존 선택 차감 및 새 선택 가산
- 사용자 선택과 후보별 집계 동시 변경
- 현재 집계 스냅샷 반환

투표 마감 시에도 제출 차단과 집계 조회를 원자적으로 처리합니다. DB 저장에 성공한 뒤에만 Redis 스냅샷을 삭제하므로, DB 오류가 발생하면 닫힌 스냅샷으로 재시도할 수 있습니다.

관련 코드:
- [`RedisMenuVoteRepository`](storage/redis/src/main/java/com/gm/redis/domain/vote/RedisMenuVoteRepository.java)
- [`MenuVoteFinalizationService`](core/src/main/java/com/gm/core/domain/vote/candidate/service/menuvote/MenuVoteFinalizationService.java)

### 2. REST를 상태 기준으로 둔 실시간 동기화

WebSocket 이벤트는 모바일 네트워크나 재연결 과정에서 유실될 수 있습니다. 따라서 상태 변경은 REST에서 수행하고, STOMP는 변경 사실을 알리는 신호로만 사용합니다.

```text
REST 명령 → DB/Redis 상태 변경 → commit 후 STOMP 이벤트
                                      ↓
재접속/이벤트 유실 → REST 현재 상태 조회로 복구
```

STOMP CONNECT에서 JWT를 검증하고, SUBSCRIBE 시 투표 세션 소속 그룹의 활성 멤버인지 다시 확인합니다. 클라이언트 SEND는 차단하여 서버 전용 topic 이벤트 위조를 막습니다.

관련 코드:
- [`VoteStompAuthenticationInterceptor`](api/src/main/java/com/gm/api/websocket/VoteStompAuthenticationInterceptor.java)
- [`VoteStompSubscriptionInterceptor`](api/src/main/java/com/gm/api/websocket/VoteStompSubscriptionInterceptor.java)
- [`VoteCurrentStateService`](core/src/main/java/com/gm/core/domain/vote/candidate/service/state/VoteCurrentStateService.java)

### 3. 안전 규칙과 AI 역할 분리

AI를 추천의 최종 결정권자로 두지 않았습니다.

```text
알레르기·제외 메뉴 hard filter
→ 선호/비선호·최근 선택·인기도 점수화
→ 카테고리 다양성 보정
→ 검증된 후보만 AI에 전달
→ AI 결과 whitelist 재검증
→ 실패 시 결정론 후보로 fallback
```

표준 알레르기와 명시적 제외 메뉴는 서버에서 결정적으로 차단합니다. AI는 허용된 후보 안에서 취향과 다양성을 반영하는 보조 역할만 수행합니다.

관련 코드:
- [`RecommendationService`](core/src/main/java/com/gm/core/domain/recommendation/service/RecommendationService.java)
- [`RecommendationCurationService`](core/src/main/java/com/gm/core/domain/recommendation/service/RecommendationCurationService.java)
- [`OpenAiMenuCurationAdapter`](client/src/main/java/com/gm/client/openai/adapter/OpenAiMenuCurationAdapter.java)

### 4. RabbitMQ 중복 소비 방지

추천과 식당 검색처럼 지연 가능성이 큰 작업은 RabbitMQ consumer로 분리했습니다. DB를 변경하는 consumer는 이벤트 처리 이력과 비즈니스 변경을 같은 트랜잭션으로 묶는 Inbox 경로를 사용합니다.

- 최초 eventId만 업무 로직 실행
- DB 처리 실패 시 처리 이력도 함께 rollback
- broker 재전달 시 같은 eventId의 중복 DB 반영 방지
- 예외를 삼키지 않고 retry 후 DLQ로 이동

관련 코드:
- [`InboxEventConsumer`](mq/src/main/java/com/gm/mq/support/InboxEventConsumer.java)
- [`RecommendationEventListener`](mq/src/main/java/com/gm/mq/recommendation/RecommendationEventListener.java)

Inbox는 중복 DB 반영을 줄이지만 외부 API 호출까지 물리적인 exactly-once로 만들지는 않습니다. DB commit과 메시지 발행 사이의 유실 가능성은 Transactional Outbox 도입 전까지 남아 있습니다.

## 아키텍처

```mermaid
flowchart LR
    Client[React Client]
    API[api<br/>REST · Security · STOMP]
    Core[core<br/>Domain · Use Cases · Ports]
    DB[storage:db<br/>MySQL · JPA · QueryDSL]
    Redis[storage:redis<br/>Vote · Invite · Token State]
    MQ[mq<br/>RabbitMQ Publisher · Consumer · Inbox]
    ClientModule[client<br/>Naver · OpenAI · Kakao]

    Client -->|REST / STOMP| API
    API --> Core
    API --> MQ
    Core --> DB
    Core --> Redis
    Core --> ClientModule
    MQ --> Core
```

모듈별 책임과 데이터 흐름은 [ARCHITECTURE.md](docs/ARCHITECTURE.md)에 정리했습니다.

## 기술 스택

| 영역 | 기술 |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot, Spring Security, Spring Data JPA |
| Database | MySQL 8.4, JPA, QueryDSL |
| In-memory | Redis 7.4, Lua Script |
| Messaging | RabbitMQ, Spring AMQP |
| Realtime | WebSocket, STOMP |
| Authentication | Naver OAuth2, JWT, HttpOnly Refresh Cookie |
| External API | OpenAI API, Kakao Local API |
| Test | JUnit 5, Testcontainers, ArchUnit |
| Build/Infra | Gradle, Docker, Docker Compose, GitHub Actions |

## 모듈 구조

```text
api/             HTTP API, Security, WebSocket, Scheduler
core/            도메인 모델, 유스케이스, Repository/외부 연동 Port
client/          OpenAI·Kakao 외부 API Adapter
mq/              RabbitMQ 발행·소비, Inbox 기반 중복 처리 방지
storage/db/      MySQL JPA·QueryDSL Adapter
storage/redis/   투표·초대·토큰 상태 Redis Adapter
db/              스키마와 메뉴 마스터 데이터
docs/            아키텍처, 기술 결정, 시연 자료
```

## 실행

### 요구 사항

- Docker 및 Docker Compose
- 또는 Java 21과 MySQL 8.4, Redis 7.4, RabbitMQ 4
- Naver OAuth, OpenAI, Kakao Local API 자격 증명

### Docker Compose

```bash
cp .env.example .env
# .env의 비밀번호와 외부 API 값을 입력

docker compose up --build
```

- API: `http://localhost:8080`
- RabbitMQ 관리 화면: `http://localhost:15672`
- 실제 비밀번호와 API 키가 들어가는 `.env`, `application.yml`은 Git에서 제외됩니다.
- DB 초기 SQL은 **빈 MySQL volume의 최초 기동에만** 실행됩니다.

## 검증

```bash
./gradlew clean test :api:bootJar --no-daemon --console=plain
```

API 통합 테스트는 Testcontainers의 MySQL·Redis·RabbitMQ를 사용하므로 Docker가 필요합니다. GitHub Actions에서도 Java 21 환경으로 동일 명령을 실행하도록 구성했습니다.

2026-09-07 테스트 결과와 재현 코드를 추가했습니다.

| 추가 검증 | 결과 |
|---|---|
| 투표·마감·재추천 단위/Redis 통합 테스트 | 32개 통과, 실패·오류·스킵 0 |
| 재추천 비교 실험 | 본 측정 600건 모두 정상 처리 |
| HTTP 응답 p95 | 동기 비교 구현 3,168ms → 비동기 64ms, 약 98% 감소 |
| 추천 결과 완료 p95 | 동기 3,165ms / 비동기 3,169ms |

AI 지연 3초·2 req/s·추천 Consumer 8개 조건의 통제 실험입니다. 추천 계산 속도 개선이나 과거 운영 버전의 전후 비교를 의미하지 않습니다.

[전체 검증 결과](docs/VERIFICATION.md) · [재추천 비교 보고서](benchmarks/rerecommend/REPORT.md) · [원시 CSV](benchmarks/rerecommend/results/measured-01/samples.csv)

## 현재 한계와 개선 방향

이 저장소는 기술 선택을 과장하지 않고 현재 보장 범위를 함께 기록합니다.

- STOMP simple broker와 WebSocket session registry는 단일 API 인스턴스 기준입니다.
- DB commit 이후 RabbitMQ 직접 발행에는 crash gap이 남아 있어 Outbox가 후속 과제입니다.
- 추천·식당 검색 완료 이벤트의 사용자 push listener는 아직 TODO이며, 상태 조회 복구 경로 보강이 필요합니다.
- DB 스키마는 Docker init SQL 방식이라 Flyway 기반 versioned migration으로 전환할 필요가 있습니다.
- 최종 투표 시작 시점의 유권자 ID 집합 고정과 활성 투표 세션 DB 불변식 보강이 필요합니다.

상세 내용은 [IMPROVEMENTS.md](docs/IMPROVEMENTS.md)를 참고하세요.

## 자료

- [시연 영상](docs/assets/demo.mp4)
- [발표 자료](docs/assets/presentation.pdf)
- [기획안](docs/assets/project-plan.docx)
- [ERD 원본](docs/assets/erd.png)
- [시연 안내](docs/DEMO.md)

## 팀 구성

| 이름 | 역할 |
|---|---|
| 이경주 | 팀장 · 투표 |
| 박준서 | 그룹 · 초대 |
| 설승환 | 인프라 · 프론트 · AI |
| 정규동 | 회원 · 인증 |
| 최민혁 | 식당 · 지도 |

프로젝트 기간: 2026.07.16 ~ 2026.07.27
