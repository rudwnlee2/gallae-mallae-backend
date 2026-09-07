# 투표·마감·재추천 테스트 실행 결과

아래 RabbitMQ·응답시간 미검증 표기는 이 테스트 실행 시점 기준이며, 이후 [재추천 벤치마크](../../../benchmarks/rerecommend/REPORT.md)에서 정상 경로와 지연을 추가 검증했다.

- 실행일: 2026-09-07 KST. XML 실행 시각: 14:01:20–14:02:37에 각 테스트 클래스 시작.
- 기여 확인: 계획에 적힌 `901afeb2`는 로컬에서 조회되지 않음. 작성자/PR 기여 검증은 미완료.
- 환경: Ubuntu OpenJDK 21.0.7, Gradle 9.5.1, Linux 6.6.114.1-microsoft-standard-WSL2 amd64, Docker Engine 29.6.1.
- Redis: `redis:7.4-alpine`, digest `sha256:e7723ff73d963f5cc6d9c4643ea3d989527a402a319239054e9472a7fb9219a2`.
- 외부 서비스용 .env를 추가하거나 로드하지 않음. Redis는 Testcontainers 전용 컨테이너 사용.
- 최초 샌드박스 실행은 Gradle 캐시 잠금 파일 쓰기 권한으로 테스트 시작 전 차단. 권한 승인 후 아래 명령 실행 완료.

## 실행

```bash
./gradlew :core:test --tests '*MenuVoteFinalizationServiceTest' --tests '*ExpiredMenuVoteFinalizationServiceTest' --tests '*FinalMenuSelectionServiceTest' :storage:redis:test --tests '*RedisMenuVoteRepositoryTest' --tests '*RedisMenuVoteRepositoryIntegrationTest' --rerun-tasks --console=plain
```

실행 1회. 종료 코드 0, `BUILD SUCCESSFUL in 3m 1s`, 9 actionable tasks 모두 executed.
`processTestResources NO-SOURCE`는 리소스 작업이며 테스트 성공 건수에 포함하지 않음.
총 32개 실행, 실패 0, 오류 0, 스킵 0. 종료 후 `docker ps` 결과 실행 중인 컨테이너 0개.

| 테스트 클래스 | 실행 | 실패 | 오류 | 스킵 |
| --- | ---: | ---: | ---: | ---: |
| FinalMenuSelectionServiceTest | 8 | 0 | 0 | 0 |
| ExpiredMenuVoteFinalizationServiceTest | 2 | 0 | 0 | 0 |
| MenuVoteFinalizationServiceTest | 7 | 0 | 0 | 0 |
| RedisMenuVoteRepositoryIntegrationTest | 14 | 0 | 0 | 0 |
| RedisMenuVoteRepositoryTest | 1 | 0 | 0 | 0 |

## 검증된 범위

- Redis 통합: 최초 선택·순차 변경·동일 선택 중복 방지, 잘못된 후보 거절, 기한 경과 거절, 마감 스냅샷 재사용·복구 TTL 갱신, 저장 완료 후 삭제.
- 서로 다른 사용자 40명, 8개 스레드 풀 제출 후 GO 20 / MAYBE 20 / NO 0 / 총 40 집계 확인. 정확한 동시 시작 장벽은 없고 Future 예외 수집 및 개인 선택 전체 대조는 하지 않는 기존 테스트임.
- 마감 단위: Mock DB 저장 실패 시 Redis 삭제 미호출, 이미 저장된 세션의 중복 저장 방지·정리 재시도, 개별 실패 후 배치 내 다음 세션 처리.
- 재추천 단위: 상태 전환, AfterCommitExecutor에 전달한 콜백을 직접 실행한 후 SurveyRequested 이벤트의 그룹·세션 확인. 실제 트랜잭션 커밋과 RabbitMQ 송수신은 검증하지 않음.
- 코드 기본값: Redis TTL 2시간, 마감 복구 TTL 24시간, 스케줄 fixed delay 기본 1분, 배치 상한 100개. Redis 통합 테스트는 2시간/24시간을 직접 주입. 실제 스케줄 실행은 이번 검증에 포함되지 않음.

## 미검증 및 표현 제한

- 같은 사용자의 동시 선택 변경, 다수 사용자의 변경 경합, 제출·마감 경합의 장벽 기반 반복 검증은 미실행.
- 실제 MySQL 저장 실패 주입부터 다음 스케줄 재선정·재저장·자동 정리까지의 종단 복구는 미검증.
- 실제 RabbitMQ 전달·소비·결과 연결, 브로커 장애, 비동기 API 응답 및 응답시간 비교는 미검증.
- 기존 테스트 실행 결과이며 신규 시나리오나 구현 변경은 없음. WebSocket 검증 제외.
- 결과 요약 예: “투표·마감 재처리·재추천 관련 단위 테스트 18개와 Redis 통합 테스트 14개를 실행해 모두 통과했다.” 전체 종단 복구나 성능 개선을 검증했다고 표현하지 않음.

## 근거

이번 실행 XML 사본은 `xml/core/`, `xml/storage/redis/`에 보관.
HTML 보고서 경로: `core/build/reports/tests/test/index.html`, `storage/redis/build/reports/tests/test/index.html` (저장소 루트 기준).
