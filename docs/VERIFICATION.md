# 검증 결과

2026-09-07 추가 검증으로 투표·마감·재추천 관련 **32개 테스트가 통과**했고, 재추천 동기·비동기 비교 **600건이 모두 정상 처리**됐다. 실행 근거와 재현 방법을 아래에 정리했다.

## 투표·마감·재추천 기능 검증

| 대상 | 실행 | 실패/오류/스킵 |
| --- | ---: | ---: |
| RedisMenuVoteRepositoryTest | 1 | 0/0/0 |
| RedisMenuVoteRepositoryIntegrationTest | 14 | 0/0/0 |
| MenuVoteFinalizationServiceTest | 7 | 0/0/0 |
| ExpiredMenuVoteFinalizationServiceTest | 2 | 0/0/0 |
| FinalMenuSelectionServiceTest | 8 | 0/0/0 |
| 합계 | 32 | 0/0/0 |

단위 테스트 18개와 실제 Redis 통합 테스트 14개다. 선택 변경·동일 요청 중복 집계 방지·마감 이후 제출 거절·마감 스냅샷 유지와 재사용을 확인했다. 저장 실패는 Mock DB 기반 단위 검증이다. 서로 다른 사용자 40명의 제출은 스레드 풀 8개에서 최종 GO 20/MAYBE 20/총 40 집계를 확인했으며, 정확한 동시 시작이나 같은 사용자의 선택 변경 경합까지 검증한 것은 아니다.

[실행 명령·환경·세부 범위 및 XML](verification/vote-finalization-test-results/results.md)

## 재추천 동기·비동기 응답시간

실제 HTTP·MySQL·Redis·RabbitMQ와 추천 서비스를 사용하고, 외부 AI만 3초 지연 로컬 HTTP 서버로 대체했다. 2 req/s, 방식별 100건 × 3회, 워밍업 60건 별도. 아래 p95는 방식별 전체 300개 원시 표본 기준이다.

| 항목 | 동기 비교 구현 | 현재 비동기 경로 |
| --- | ---: | ---: |
| HTTP 응답 p95 | 3,167.94ms | 64.04ms |
| 추천 결과 완료 p95 | 3,164.61ms | 3,169.03ms |
| 정상 응답·결과 정합성 통과 | 300/300 | 300/300 |

**HTTP 응답 대기시간 p95 약 98% 감소**를 확인했다. 추천 자체의 완료시간은 약 3.17초였다. 모든 요청의 MySQL 상태·후보 10개·메뉴 내용과 Redis OPEN 상태·후보 ID 정합성을 확인했다. 추천 Consumer 8개, prefetch 1 조건이며, 실험 종료 후 실행 중인 컨테이너는 0개였다.

동기는 테스트용 비교 구현이므로 과거 운영 버전과의 전후 비교가 아니다. 실제 AI 성능·최대 처리량·브라우저 UX 개선 수치로 일반화하지 않는다. 현재 publisher는 브로커 confirm을 기다리지 않으므로 빠른 HTTP 응답을 영속 접수 보장으로 표현하지 않는다.

- [정리 보고서와 결과 요약](../benchmarks/rerecommend/REPORT.md)
- [반복별 수치·실행 환경](../benchmarks/rerecommend/results/measured-01/results.md)
- [원시 CSV](../benchmarks/rerecommend/results/measured-01/samples.csv) · [배치별 큐 기록](../benchmarks/rerecommend/results/measured-01/rounds.csv)
- [벤치마크 코드·재현 방법](../benchmarks/rerecommend/README.md)

## 아직 검증하지 않은 범위

- 실제 MySQL 저장 실패 주입부터 다음 스케줄 재처리·저장·정리까지의 종단 자동 복구
- 같은 사용자의 동시 선택 변경, 다수 사용자의 변경 경합, 제출·마감 경합 반복 실험
- 브로커 장애·누락·중복 요청의 종단 신뢰성, 실제 AI 호출 및 고부하 포화 구간
- 사용자 화면의 진행 상태·완료/실패 안내와 체감 UX
- 전체 `clean test :api:bootJar`, 모든 Redis 통합 테스트, Docker Compose 전체 기동 및 GitHub Actions의 최신 실행 결과

이번 32개 테스트와 벤치마크 통과를 전체 테스트 스위트 통과로 해석하지 않는다. 첫 검증에서 제외한 WebSocket도 이번 범위에 포함하지 않았다.

## 이전 기록

기존 모듈 테스트·API 패키징·미디어 확인과 당시 Docker 환경 차단 이력은 [이전 검증 기록](verification/previous-results.md)에 보존했다. 그중 RedisMenuVoteRepositoryIntegrationTest와 재추천 정상 경로는 위의 후속 검증 결과가 추가된 상태다.
