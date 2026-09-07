# 재추천 동기·비동기 응답시간 비교 — 소규모 기동·정합성 검증

실행 상태: 전체 실행 및 결과 검증 완료

단위 ms. p50/p95는 성공 및 결과 검증을 통과한 요청의 nearest-rank 백분위수. 워밍업 제외.

| 방식 | 반복 | 요청/유효 | HTTP 실패 | 미완료 | 응답 p50 | 응답 p95 | 결과 완료 p50 | 결과 완료 p95 | 전달 대기 p95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| async | 1 | 2/2 | 0 | 0 | 52.63 | 74.22 | 3203.94 | 3220.99 | 13.00 |
| sync | 1 | 2/2 | 0 | 0 | 3213.22 | 3220.96 | 3208.97 | 3217.52 | 8.84 |

## 해석

- AI HTTP 모의 서버에 3초 지연을 설정한 통제 실험. 실제 AI API 성능 수치가 아님.
- sync는 같은 HTTP API에서 같은 추천 Listener/inbox/저장 처리를 직접 수행하는 테스트 비교 구현. 과거 운영 버전이 아님.
- async는 실제 RabbitEventPublisher → RabbitMQ → RecommendationEventListener 경로.
- 결과 완료는 DB 커밋 후 SurveyListReady 발행 진입 시각. 각 세션의 MySQL 상태·후보 10개·메뉴 내용과 Redis OPEN 상태·후보 ID 정합성 검증.
- 전달 대기는 이벤트 발행 진입부터 추천 서비스 진입까지이며, 순수 브로커 대기시간과 다름.
- 부하 생성기와 API·모의 AI가 같은 JVM/호스트. 네트워크 왕복·브라우저 화면·사용자 행동 개선은 측정하지 않음.
- 접수 응답은 204이며 publisher confirm을 기다리지 않음. 영속 접수 보장·장애 복구 검증으로 해석하지 않음.
- 단일 요청률 2 req/s에서 측정. 최대 처리량·포화 구간·고부하 성능 개선은 주장하지 않음.

## 실행 환경

```text
started=2026-09-07T05:24:44.722830600Z
java=21.0.9
os=Windows 11 10.0
availableProcessors=8
maxHeapBytes=1073741824
rps=2.0
aiDelayMs=3000
consumers=8
prefetch=1
smoke=true

```

원시 근거: `samples.csv`, `rounds.csv`, `summary.json`. 재현 절차는 상위 README.md 참조.
