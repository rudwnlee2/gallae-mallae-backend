# 갈래말래 Backend

> 여러 사람의 취향을 반영한 메뉴 추천부터 투표와 식당 선택까지 연결하는 그룹 의사결정 서비스

[시연 영상](docs/assets/demo.mp4) · [주요 문제와 해결](#주요-문제와-해결) · [검증 결과](docs/VERIFICATION.md)

## 프로젝트 소개

갈래말래는 함께 식사할 때 반복되는 “오늘 뭐 먹지?”를 그룹원의 선호와 투표로 결정하는 서비스입니다. 알레르기·제외 조건을 반영해 메뉴 후보를 추천하고, 각 후보에 대한 `갈래 / 애매하긴해 / 말래` 응답을 모아 최종 메뉴와 주변 식당을 선택합니다.

| 항목 | 내용 |
|---|---|
| 개발 기간 | 2026.07.16 ~ 2026.07.27 |
| 팀 규모 | 5명 |
| 담당 | 팀장 · 투표 도메인 설계 및 구현 |

서비스는 **선호 입력 → 메뉴 추천 → 후보별 투표 → 최종 메뉴 선택 또는 추천 → 주변 식당 선택** 순서로 진행됩니다.

[서비스 시연 보기](docs/assets/demo.mp4) · [시연 흐름 안내](docs/DEMO.md)

## 담당 역할

투표 제출부터 선택 변경·마감·최종 메뉴 선택까지의 상태 전이와 저장 흐름을 담당했습니다.

| 담당 범위 | 구현 내용 |
|---|---|
| 투표 변경·집계 | Redis Hash와 Lua Script로 기존 선택 차감, 새 선택 반영, 집계 갱신을 원자적으로 처리 |
| 마감·결과 저장 | 마감 스냅샷 고정, MySQL 저장, 커밋 후 Redis 정리와 재시도 경로 구성 |
| 추천 요청·비동기 처리 연동 | 추천 상태 전환과 커밋 후 추천 요청 이벤트 발행을 연결 |

추천의 상태 처리와 이벤트 연결을 맡았으며, 추천 알고리즘·AI 연동·RabbitMQ 구축 등 팀 전체 구현과 담당 범위를 구분합니다. 전체 역할은 하단의 [팀 구성](#팀-구성)에 정리했습니다.

## 주요 결과

| 검증 항목 | 결과 |
|---|---|
| 투표·마감·추천 단위 및 Redis 통합 테스트 | **32개 통과**, 실패·오류·스킵 0 |
| 추천 요청의 HTTP 응답 대기시간 p95 | 동기 비교 구현 **3,168ms → 비동기 64ms**, 약 **98% 감소** |
| 추천 결과 완료 p95 | 동기 **3,165ms** / 비동기 **3,169ms** |
| 추천 결과 정합성 | 측정 요청 **600건 모두 정상 처리**, MySQL·Redis 결과 확인 |

AI 호출 지연 3초·2 req/s·추천 Consumer 8개 조건의 통제 실험입니다. 동기는 동일한 추천 처리를 수행하는 비교용 구현이며, 측정된 효과는 **추천 작업을 기다리는 시간을 HTTP 응답에서 분리한 것**입니다.

[기능 검증 근거](docs/verification/vote-finalization-test-results/results.md) · [응답시간 비교 보고서](benchmarks/rerecommend/REPORT.md)

## 시스템 구조

![갈래말래 시스템 아키텍처](docs/assets/system-architecture.png)

백엔드는 하나의 Spring Boot 애플리케이션으로 배포하며, API·도메인·저장소·외부 연동·메시징 책임을 모듈로 분리했습니다.

| 구성 | 기술 | 역할 |
|---|---|---|
| 프론트엔드 | React · Vite | 선호 입력, 투표, 결과 조회 |
| 백엔드 | Java 21 · Spring Boot | 인증, 도메인 정책, 상태 전이, REST API |
| 영구 저장 | MySQL 8.4 · JPA · QueryDSL | 사용자·그룹·투표 세션·후보·최종 결과 보관 |
| 투표 상태 | Redis 7.4 · Lua | 진행 중 선택·집계, 초대 코드와 토큰 상태 관리 |
| 비동기 처리 | RabbitMQ · Spring AMQP | 추천·식당 검색 작업 전달과 소비, 실패 메시지 처리 |
| 외부 연동 | Naver OAuth2 · OpenAI · Kakao Local API | 로그인, 메뉴 큐레이션, 주변 식당 검색 |
| 검증·실행 | JUnit 5 · Testcontainers · Gradle · Docker | 테스트 인프라 격리, 빌드와 실행 |

투표 요청과 결과 조회는 REST API로 처리합니다. 진행 중 선택과 집계는 Redis에, 영구 데이터는 MySQL에 저장합니다. 추천·식당 검색은 백엔드 Consumer가 메시지를 소비한 뒤 외부 API를 호출하는 흐름입니다.

[모듈 구조와 데이터 흐름](docs/ARCHITECTURE.md) · [ERD](docs/assets/erd.png)

## 주요 문제와 해결

### 1. 선택 변경이 겹쳐도 투표 집계를 일관되게 유지하기

**문제** — 한 사용자가 `갈래`에서 `애매하긴해`로 바꾸면 기존 집계를 줄이고 새 집계를 늘려야 합니다. 사용자 선택과 집계를 따로 갱신하면 요청이 겹칠 때 선택 내역과 집계가 어긋날 수 있습니다.

**선택과 이유** — 세션별 Redis Hash에 투표 상태를 모으고, Lua Script 한 번으로 투표 가능 여부 확인·이전 선택 차감·새 선택 저장·집계 반영을 처리했습니다. 동일 선택을 재요청하면 집계를 중복 반영하지 않고, 마감 여부도 같은 연산 안에서 확인합니다.

**확인한 결과** — 실제 Redis에서 순차 선택 변경, 동일 선택 재요청, 잘못된 후보와 마감 이후 제출 거절을 검증했습니다. 서로 다른 사용자 40명의 제출을 8개 스레드 풀에서 처리한 테스트에서는 `갈래 20 / 애매 20 / 총 40` 집계를 확인했습니다.

[Redis 투표 구현](storage/redis/src/main/java/com/gm/redis/domain/vote/RedisMenuVoteRepository.java) · [Redis 통합 테스트](storage/redis/src/test/java/com/gm/redis/domain/vote/RedisMenuVoteRepositoryIntegrationTest.java)

### 2. 마감 후 DB 저장이 실패해도 결과를 다시 처리할 수 있게 하기

**문제** — 투표를 닫은 뒤 DB 저장이 실패하면 이미 마감된 결과를 다시 저장해야 합니다. 저장 전에 Redis 데이터를 지우거나 재시도마다 집계를 다시 만들면 복구에 필요한 결과를 잃을 수 있습니다.

**선택과 이유** — Redis에서 제출 차단과 마감 스냅샷 생성을 원자적으로 처리하고, 고정된 스냅샷을 MySQL에 저장합니다. Redis 정리는 DB 커밋 이후에 실행합니다. 이미 저장된 세션을 다시 처리할 때는 결과를 중복 저장하지 않고 남은 정리를 재시도합니다.

**확인한 결과** — 단위 테스트에서 DB 저장 실패 시 Redis 삭제가 호출되지 않는지, 이미 저장된 결과가 중복 저장되지 않는지 확인했습니다. Redis 통합 테스트에서는 반복 마감 시 같은 스냅샷이 유지되는지 검증했습니다.

[마감 서비스](core/src/main/java/com/gm/core/domain/vote/candidate/service/menuvote/MenuVoteFinalizationService.java) · [만료 세션 처리](core/src/main/java/com/gm/core/domain/vote/candidate/service/menuvote/ExpiredMenuVoteFinalizationService.java) · [저장 실패 테스트](core/src/test/java/com/gm/core/domain/vote/candidate/service/menuvote/MenuVoteFinalizationServiceTest.java)

### 3. 추천 작업의 대기를 HTTP 요청 처리에서 분리하기

**문제** — 외부 추천 작업을 요청 안에서 끝까지 기다리면, 추천이 완료될 때까지 HTTP 응답도 반환할 수 없습니다. 추천 연결에서는 세션의 상태 전환과 추천 작업 시작 시점도 맞춰야 합니다.

**선택과 이유** — 추천 요청의 권한·상태를 검증해 `MENU_RECOMMENDING`으로 전환하고, 트랜잭션 커밋 후 `SurveyRequested` 이벤트를 발행하도록 연결했습니다. 이후 기존 RabbitMQ Consumer가 추천을 생성하고 후보와 세션 상태를 저장합니다.

**확인한 결과** — 같은 추천·저장 처리를 사용하는 동기 비교 구현과 현재 비동기 경로를 측정했습니다. 응답 p95는 약 98% 줄었고, 추천 결과 완료 p95는 두 방식 모두 약 3.17초였습니다. 실제 HTTP·MySQL·Redis·RabbitMQ를 사용해 600건의 저장 결과를 확인했습니다.

[추천 상태·이벤트 연결](core/src/main/java/com/gm/core/domain/vote/candidate/service/finalmenu/FinalMenuSelectionService.java) · [커밋 후 실행](core/src/main/java/com/gm/core/transaction/AfterCommitExecutor.java) · [비교 코드](benchmarks/rerecommend/src/com/gm/benchmark/RerecommendLatencyBenchmark.java) · [측정 보고서](benchmarks/rerecommend/REPORT.md)

## 검증 방법과 결과

기능 검증은 **단위 테스트 18개 + 실제 Redis 통합 테스트 14개**로 수행했습니다. 저장 실패 단위 검증과 Redis 통합 검증의 범위는 각각 구분해 기록했습니다.

추천 비교에서는 요청마다 독립 회원·그룹·세션을 준비하고, 양쪽에 동일한 3초 지연 AI 모의 HTTP 서버를 연결했습니다. 각 방식에서 워밍업 후 100건씩 3회 실행했으며, 아래 수치는 워밍업 60건을 제외한 방식별 전체 300개 표본 기준입니다.

| 지표 | 동기 비교 구현 | 비동기 |
|---|---:|---:|
| HTTP 응답 p50 | 3,120.60ms | 47.11ms |
| HTTP 응답 p95 | 3,167.94ms | 64.04ms |
| 추천 결과 완료 p95 | 3,164.61ms | 3,169.03ms |
| 정상 응답·결과 정합성 통과 | 300/300 | 300/300 |

결과 완료는 요청 시작부터 DB 커밋 후 완료 이벤트 발행 진입까지 측정했습니다. 각 세션의 MySQL 상태·후보 10개·메뉴 내용과 Redis OPEN 상태·후보 ID를 별도 조회로 확인했습니다. 브라우저의 화면 갱신 시간이나 실제 AI 서비스의 성능을 측정한 수치는 아닙니다.

[전체 검증 기록](docs/VERIFICATION.md) · [반복별 측정값](benchmarks/rerecommend/results/measured-01/results.md) · [원시 CSV](benchmarks/rerecommend/results/measured-01/samples.csv) · [벤치마크 실행 방법](benchmarks/rerecommend/README.md)

## 실행 방법과 상세 문서

Docker·Docker Compose와 Naver OAuth·OpenAI·Kakao Local API 설정이 필요합니다.

```bash
cp .env.example .env
# .env에 로컬 실행용 비밀번호와 외부 API 값을 입력

docker compose up --build
```

API는 `http://localhost:8080`, RabbitMQ 관리 화면은 `http://localhost:15672`에서 확인합니다. DB 초기 SQL은 빈 MySQL 볼륨의 최초 기동 시 적용됩니다.

테스트용 컨테이너를 사용하는 전체 검증 명령은 다음과 같습니다. 앞서 정리한 32개 테스트와 벤치마크의 통과를 전체 스위트 통과로 집계하지 않았습니다.

```bash
./gradlew clean test :api:bootJar --no-daemon --console=plain
```

| 문서 | 내용 |
|---|---|
| [아키텍처](docs/ARCHITECTURE.md) | 모듈 의존 관계, 데이터 소유권, 인증·비동기 처리 구조 |
| [검증 결과](docs/VERIFICATION.md) | 실행 범위, 테스트 결과, 측정 근거 |
| [ERD](docs/assets/erd.png) | 데이터 모델 |
| [시연 안내](docs/DEMO.md) · [발표 자료](docs/assets/presentation.pdf) · [기획안](docs/assets/project-plan.docx) | 서비스 흐름과 프로젝트 자료 |

### 팀 구성

| 이름 | 역할 |
|---|---|
| 이경주 | 팀장 · 투표 |
| 박준서 | 그룹 · 초대 |
| 설승환 | 인프라 · 프론트 · AI |
| 정규동 | 회원 · 인증 |
| 최민혁 | 식당 · 지도 |
