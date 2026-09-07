# 재추천 응답시간 비교

아래 명령의 새 출력 경로를 사용하면 보관된 결과를 덮어쓰지 않는다.

운영 코드 변경 없이 실제 재추천 API의 동기 비교 구현과 현재 RabbitMQ 비동기 경로를 측정한다.
현재 작업 트리 기준이며 과거 운영 버전의 전후 비교가 아니다.

## 준비

- JDK 21, Gradle wrapper, Docker Desktop. WSL 실행 시 해당 배포판 연동이 필요하며, Windows에서 직접 실행하면 WSL 연동 없이 실행할 수 있다.
- 운영 `.env` 불필요. 기존 `ApiIntegrationTestContainers`가 MySQL 8.4, Redis 7.4-alpine, RabbitMQ 4-management를 새로 생성한다.
- 모의 AI는 로컬 HTTP 서버로 실행되며 외부 유료 API는 호출하지 않는다.
- 애플리케이션은 테스트 리소스 `application.yml`의 테스트용 인증 설정을 사용한다.
- 원시 데이터가 있는 출력 디렉터리는 재사용하지 않는다. 기존 결과를 덮어쓰면 실패하도록 구성했다.

저장소 루트에서 실행한다.

```bash
# 먼저 인프라 연결 및 결과 정합성 smoke: 각 방식 워밍업 1건 + 측정 2건
./gradlew -I benchmarks/rerecommend/benchmark.init.gradle :api:rerecommendBenchmark \
  -PbenchSmoke=true -PbenchOutput=benchmarks/rerecommend/results/smoke-next --console=plain

# 본 측정: 각 방식/반복마다 워밍업 10건 + 측정 100건, 3회 반복
./gradlew -I benchmarks/rerecommend/benchmark.init.gradle :api:rerecommendBenchmark \
  -PbenchOutput=benchmarks/rerecommend/results/measured-next --console=plain

python3 benchmarks/rerecommend/summarize.py benchmarks/rerecommend/results/measured-next
python3 -m unittest discover -s benchmarks/rerecommend -p test_summarize.py
```

명시적으로 init 스크립트를 지정할 때만 벤치마크 소스를 추가한다. 일반 테스트에는 들어가지 않는다.
본 측정은 부하 전송만 약 5분 30초이며 컨테이너·애플리케이션 시작/fixture 준비/결과 대기로 더 걸린다.

Windows PowerShell에서는 저장소 루트에서 `./gradlew` 대신 `.\gradlew.bat`을 사용하고 명령을 한 줄로 입력한다. 이번 실험은 Windows Docker 경로로 실행한다.

## 비교 조건

| 항목 | 조건 |
| --- | --- |
| HTTP | 실제 랜덤 포트의 PUT `/api/groups/{groupId}/vote-sessions/{sessionId}/menu-candidates/re-recommend`, JWT 인증, 정상 응답 204 |
| 공통 데이터 | 회원 1명인 독립 그룹·MENU_SELECTION 세션, 기존 후보 0개, 동일 메뉴 마스터 20개, 선호/알레르기 없음 |
| 실제 추천 | 결정론 스코어링 → 큐레이션 검증 → 후보 10개 저장 → MENU_VOTING 전이·Redis 초기화 |
| 모의 AI | 같은 이름 목록에서 사전순 10개, 같은 설명, HTTP 서버 3,000ms 대기 |
| sync | SurveyRequested 발행 위치에서 같은 RecommendationEventListener를 직접 호출. REQUIRES_NEW로 inbox·추천·저장을 커밋하고 HTTP 반환 |
| async | 원래 RabbitEventPublisher → 실제 RabbitMQ → 원래 RecommendationEventListener |
| 트랜잭션 | 두 경로 모두 요청 상태 전이 커밋 후 추천 트랜잭션을 시작 |
| 부하 | 응답 완료와 무관하게 500ms 간격으로 전송, 2 req/s. HTTP 부하 생성 스레드 32개 |
| Consumer | 추천 큐 8개, prefetch 1. 테스트 속성은 전체 simple listener에 적용 |
| DB 연결 | Hikari 최대 32개. 같은 앱·호스트·JVM·설정에서 양쪽 실행 |
| 반복 순서 | sync→async, async→sync, sync→async. 각 모드마다 워밍업 |
| 라운드 정리 | 결과 검증 후 세션·그룹·회원·Redis 투표·요청 제한 키·inbox 정리. 메뉴 마스터 유지 |

이는 기존 후보가 모두 제외된 재추천 조건 하나다. 후보가 하나 남은 경우, 다양한 그룹 크기/선호, 외부 AI 변동성은 이 실험 범위가 아니다.

## 시계와 지표

모든 기간은 같은 JVM의 `System.nanoTime()`으로 측정한다.

- `response_ms`: HTTP 전송 직전부터 응답 본문 수신 완료까지. 모의 AI 대기 및 JWT/Redis/MySQL 경로 포함.
- `completion_ms`: 요청 전송 직전부터 Listener의 커밋 후 SurveyListReady 발행 진입까지. DB 커밋 뒤 Redis 초기화 콜백 지연도 포함될 수 있다. 브라우저가 결과를 표시한 시점은 아니다.
- `handoff_ms`: SurveyRequested 발행 진입부터 추천 서비스 진입까지. 직렬화·전송·Consumer/inbox 대기를 포함하므로 순수 큐 대기시간이라고 부르지 않는다.
- `ai_ms`: 모의 AI HTTP 왕복 시간. 설정 3초보다 짧으면 검증 실패.
- `dispatch_lag_ms`: 예정한 전송 시각과 실제 HTTP 전송 시작의 차이. 부하 발생기의 지연을 숨기지 않는다.
- `rounds.csv`: 요청 수·HTTP 204 수·커밋 완료 관측 수·라운드 종료 시 큐 ready 수·consumer 수. ready는 unacked를 포함하지 않는다.
- 모든 HTTP Future를 회수하고, 마지막 HTTP 응답 후 최대 60초 결과 완료를 기다린다. 각 요청 HTTP timeout은 45초.
- 각 요청의 DB 상태, 후보 수 10개, 저장된 메뉴 이름 목록을 새 DB 조회로 대조한다. Redis 투표 상태가 OPEN이고 같은 후보 ID 10개를 포함하는지도 확인한다. AI 호출 횟수가 요청 수와 일치해야 한다.
- p50/p95는 nearest-rank. 워밍업 제외. 오류 요청은 지연 백분위에서 제외하되 요청/실패/미완료 수에 반드시 남긴다.

`SUCCESS` 파일은 전체 배치의 HTTP·DB 정합성·AI 호출 수·큐/DLQ 검증을 모두 통과한 경우만 생성된다.
부분 실행 결과에는 성능 개선 수치를 인용하지 않는다. 원시 단조 시각은 `samples.csv`에 함께 보관한다.

## 해석 한계

이 실험은 **외부 작업 대기를 HTTP 요청 처리에서 분리한 효과**를 측정한다. 추천 계산이 빨라졌거나 최대 처리량이 늘었다는 근거가 아니다.
부하 발생기·API·모의 AI가 같은 JVM이며 인프라도 같은 개발 장비에 있으므로 실서비스 절대 응답시간으로 일반화하지 않는다.
Mockito 계측과 테스트 환경 비용도 포함된다. 두 모드에 같은 계측을 적용한다.
현재 publisher는 브로커 confirm을 기다리지 않는다. 빠른 204는 영속 접수나 장애 시 무손실을 보장한다는 뜻이 아니다.
동기 비교 역시 운영의 AfterCommitExecutor가 콜백 오류를 로그로 남기는 동작을 사용하므로, 성공 HTTP만으로 성공을 판단하지 않는다.
UI 진행 상태·다른 조작 가능 여부·완료/실패 알림은 아직 측정하지 않아 UX 개선의 직접 근거로 표현하지 않는다.

권장 문구는 실측 후 `results.md`에 수치와 함께 정리한다. 실행하지 못한 경우 **구현·컴파일 검증 완료, 성능 실측 미완료**로 구분한다.
