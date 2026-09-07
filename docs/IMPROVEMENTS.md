# 현재 한계와 개선 계획

이 문서는 구현되지 않은 내용을 완료된 것처럼 표현하지 않기 위해 현재 경계를 기록합니다.

## P0 — 공개 및 실행 전 확인

### 1. 외부 자격 증명 교체

과거 로컬 `application.yml`에는 실제 credential 성격의 값이 존재했습니다. 해당 파일은 공개 저장소에서 제외했고 공개 템플릿은 환경변수 placeholder만 사용합니다.

공개 전 조치:
- 과거에 사용한 Naver OAuth, Kakao, OpenAI, JWT secret 전부 rotate
- `.env`, `application.yml` 미추적 상태 확인
- GitHub secret scanning 또는 별도 secret scanner 실행

### 2. GitHub Actions 실제 green 확인

CI는 Java 21에서 다음 명령을 실행합니다.

```bash
./gradlew clean test :api:bootJar --no-daemon --console=plain
```

로컬 WSL에서는 Docker daemon 문제로 Testcontainers 기반 API 통합 테스트 전체를 검증하지 못한 이력이 있습니다. 새 GitHub 저장소에 올린 뒤 Actions 결과가 green인지 확인해야 합니다.

2026-09-07에는 투표 관련 32개 테스트와 실제 인프라를 사용한 재추천 비교 600건을 추가 검증했습니다. [추가 결과](VERIFICATION.md)를 참고하세요. 전체 테스트 스위트와 GitHub Actions의 성공 여부는 별도로 확인해야 합니다.

## P1 — 정합성·신뢰성

### 1. 그룹당 활성 투표 세션 불변식

동시에 세션 생성 요청이 들어올 때 그룹당 활성 세션 하나를 DB가 최종 보장하도록 unique constraint 또는 조건부 상태 전이가 필요합니다.

권장:
- 서비스 사전 조회로 도메인 오류 반환
- DB unique constraint로 마지막 방어
- 동시 생성 통합 테스트

### 2. 추천 시작 조건부 상태 전이

두 요청이 동시에 `PREFERENCE_INPUT`을 읽고 추천 이벤트를 두 번 발행하지 않도록 expected status를 포함한 조건부 update가 필요합니다.

```sql
UPDATE vote_session
SET status = 'MENU_RECOMMENDING'
WHERE id = ? AND status = 'PREFERENCE_INPUT';
```

영향 행이 1일 때만 이벤트를 발행해야 합니다.

### 3. 최종 투표 유권자 snapshot

최종 후보 투표를 시작할 때 활성 멤버 수뿐 아니라 eligible user ID 집합을 Redis Set으로 고정하고, 제출 Lua에서 `SISMEMBER`로 확인해야 합니다.

### 4. Transactional Outbox

현재 after-commit 직접 발행에는 DB commit과 RabbitMQ publish 사이 crash gap이 있습니다.

권장:
- 업무 변경과 `outbox_event` 저장을 한 transaction으로 처리
- relay가 publisher confirm 이후 발행 완료 표시
- 현재 Inbox와 조합해 중복 발행에 대비

### 5. Redis rate limit 원자성

`INCR`과 최초 `EXPIRE`를 별도 명령으로 실행하면 중간 실패 시 TTL 없는 key가 남을 수 있습니다. Lua Script로 묶어야 합니다.

## P1 — 비동기 완료 복구

### 1. 추천·식당 검색 완료 알림

`VoteResultEventListener`는 완료 이벤트를 받지만 사용자 WebSocket push가 TODO입니다.

선택지:
- 실제 WebSocket push 구현
- job status/current-state polling API를 명시적인 복구 경로로 제공

### 2. 식당 검색 DLQ 복구

retry 소진 후 세션이 `RESTAURANT_SEARCHING`에 머물지 않도록 DLQ consumer가 세션을 실패 또는 재시도 가능 상태로 전이해야 합니다.

## P2 — 운영·확장

### 1. Flyway 도입

현재 Compose의 DB SQL은 빈 volume 최초 기동에만 실행됩니다. 스키마 변경 이력과 환경별 재현성을 위해 versioned migration으로 전환해야 합니다.

### 2. 다중 API 인스턴스

현재 STOMP simple broker와 WebSocket session registry는 단일 인스턴스 기준입니다. 다중 서버가 필요해지는 시점에는 다음을 검토합니다.

- broker relay
- 로그아웃/만료 철회 이벤트 전파
- shared session ownership 또는 instance routing

### 3. Refresh/logout CSRF 경계

Refresh Token이 cookie로 전달되므로 refresh/logout endpoint의 CSRF 정책을 명시적으로 검토해야 합니다.

## 결과 설명에서 사용하지 않을 표현

현재 구현 상태에서는 다음 표현을 사용하지 않습니다.

- “exactly-once 메시지 처리”
- “RabbitMQ 메시지 전달 완전 보장”
- “다중 서버 실시간 확장 완료”
- “추천·식당 검색 완료 실시간 push 구현”
- “어떤 환경에서든 동일하게 즉시 실행 가능”

대신 다음처럼 설명합니다.

> 단일 서버 MVP에서 Redis Lua 기반 원자 투표, REST snapshot 복구, 안전 우선 AI 추천, Inbox 기반 중복 DB 처리 방지를 구현했습니다. Outbox, DLQ 복구, versioned migration과 다중 서버 WebSocket 전파는 다음 확장 단계입니다.
