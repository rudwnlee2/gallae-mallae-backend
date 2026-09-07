# 재추천 동기·비동기 응답시간 비교

실행 상태: 전체 실행 및 결과 검증 완료

단위 ms. p50/p95는 성공 및 결과 검증을 통과한 요청의 nearest-rank 백분위수. 워밍업 제외.

| 방식 | 반복 | 요청/유효 | HTTP 실패 | 미완료 | 응답 p50 | 응답 p95 | 결과 완료 p50 | 결과 완료 p95 | 전달 대기 p95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| async | 1 | 100/100 | 0 | 0 | 48.17 | 70.63 | 3128.82 | 3197.43 | 10.58 |
| async | 2 | 100/100 | 0 | 0 | 48.98 | 61.08 | 3122.13 | 3151.28 | 8.78 |
| async | 3 | 100/100 | 0 | 0 | 44.35 | 58.78 | 3110.60 | 3167.30 | 9.24 |
| sync | 1 | 100/100 | 0 | 0 | 3145.43 | 3192.38 | 3143.02 | 3188.36 | 8.51 |
| sync | 2 | 100/100 | 0 | 0 | 3112.27 | 3143.20 | 3110.83 | 3139.42 | 6.82 |
| sync | 3 | 100/100 | 0 | 0 | 3113.55 | 3144.85 | 3112.25 | 3142.68 | 7.33 |

## 전체 측정 표본

반복별 p95를 평균내지 않고 워밍업을 제외한 원시 표본을 합쳐 다시 계산했다.

| 방식 | 요청/유효 | 응답 p50 | 응답 p95 | 결과 완료 p50 | 결과 완료 p95 | 전송 지연 p95 / 최대 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| async | 300/300 | 47.11 | 64.03 | 3119.34 | 3169.03 | 15.36 / 22.59 |
| sync | 300/300 | 3120.60 | 3167.94 | 3119.06 | 3164.61 | 15.92 / 38.82 |

## 조건

- 외부 지연 3초, 2 req/s, 모드별 워밍업 10건 뒤 100건 × 3회. 본 측정 600건, 워밍업 60건.
- 추천 Consumer 8개, prefetch 1, DB pool 32. 독립 회원·그룹·세션별 요청, 메뉴 20개 중 10개 저장.
- 반복 순서 sync→async / async→sync / sync→async. smoke 실행은 모드별 워밍업 1건+측정 2건만 사용.

## 해석

- AI HTTP 모의 서버에 3초 지연을 설정한 통제 실험. 실제 AI API 성능 수치가 아님.
- sync는 같은 HTTP API에서 같은 추천 Listener/inbox/저장 처리를 직접 수행하는 테스트 비교 구현. 과거 운영 버전이 아님.
- async는 실제 RabbitEventPublisher → RabbitMQ → RecommendationEventListener 경로.
- 결과 완료는 DB 커밋 후 SurveyListReady 발행 진입 시각. 각 세션의 MySQL 상태·후보 10개·메뉴 내용과 Redis OPEN 상태·후보 ID 정합성 검증.
- 전달 대기는 이벤트 발행 진입부터 추천 서비스 진입까지이며, 순수 브로커 대기시간과 다름.
- 부하 생성기와 API·모의 AI가 같은 JVM/호스트. 네트워크 왕복·브라우저 화면·사용자 행동 개선은 측정하지 않음.
- 접수 응답은 204이며 publisher confirm을 기다리지 않음. 영속 접수 보장·장애 복구 검증으로 해석하지 않음.
- 단일 요청률 2 req/s에서 측정. 최대 처리량·포화 구간·고부하 성능 개선은 주장하지 않음.

반복별 HTTP 응답 p95 감소율: 97.79%, 98.06%, 98.13%.

권장 표현: “AI 호출 지연 3초·2 req/s의 통제 실험에서 동기 비교 구현 대비 재추천 HTTP 응답 대기시간을 단축했다. 결과 저장 완료시간과 모든 요청의 결과 정합성을 함께 확인했다.”

## 실행 환경

```text
started=2026-09-07T05:26:58.336662700Z
java=21.0.9
os=Windows 11 10.0
availableProcessors=8
maxHeapBytes=1073741824
rps=2.0
aiDelayMs=3000
consumers=8
prefetch=1
smoke=false

Gradle=9.5.1
CPU=11th Gen Intel Core i7-1165G7 @ 2.80GHz; 4 cores / 8 logical processors
Host RAM bytes=16969424896
Docker Engine=29.6.1
Docker logical CPUs=8
Docker memory bytes=8220942336
mysql:8.4 digest=sha256:8dbcf531a03aade657e181b9cf2f1d1803ce621a1d55610cb44cb531ab7d7db6
redis:7.4-alpine digest=sha256:e7723ff73d963f5cc6d9c4643ea3d989527a402a319239054e9472a7fb9219a2
rabbitmq:4-management digest=sha256:ffd1b50c522ad20172ffd6716a2f41db375c7269560c8f3fb9a694e210ef0852
HEAD=f8bfbf264978364af786a8de8dceb1376588f77d with existing uncommitted changes
Command=.\gradlew.bat -I benchmarks/rerecommend/benchmark.init.gradle :api:rerecommendBenchmark -PbenchOutput=benchmarks/rerecommend/results/measured-01 --console=plain
Gradle outcome=BUILD SUCCESSFUL in 8m 55s; rerecommendBenchmark executed (not UP-TO-DATE)
Containers running after execution=0

```

원시 근거: `samples.csv`, `rounds.csv`, `summary.json`. 재현 절차는 상위 README.md 참조.
