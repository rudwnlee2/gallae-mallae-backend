# 이전 검증 기록

이 문서는 최신 결과 반영 전 기록을 보존한 것이다. 현재 상태는 [최신 검증 결과](../VERIFICATION.md)를 참고한다.

당시 검증 환경: WSL, Java 21, Docker 미연결

## 성공

### Docker 비의존 모듈 테스트

아래 통합 명령에서 Docker가 필요한 `storage:redis:test` 전까지 실제로 성공했습니다.

- `:core:test`
- `:client:test`
- `:mq:test`
- `:storage:db:test`

실행 명령:

```bash
./gradlew :core:test :client:test :mq:test :storage:db:test :storage:redis:test :api:bootJar --no-daemon --console=plain
```

### Redis 모듈 컴파일

```bash
./gradlew :storage:redis:compileTestJava --no-daemon --console=plain
```

결과: `BUILD SUCCESSFUL`

### API 패키징

```bash
./gradlew :api:bootJar --no-daemon --console=plain
```

결과: `BUILD SUCCESSFUL`

- `core`, `client`, `mq`, `storage:db`, `storage:redis`, `api` production code 컴파일 성공
- 실행 가능한 API bootJar 생성 성공

### 문서·미디어

- README를 포함한 Markdown 문서 8개의 상대 링크 확인
- Markdown fence 균형 확인
- Mermaid block 4개 확인
- 수정 파일 `git diff --check` 통과
- 시연 영상 전체 decode 확인
- 시연 영상 길이: 약 321.66초
- 압축 영상 크기: 62,436,996 bytes로 GitHub 100MB 제한 이내
- 현재 작업 트리에서 API key/private key 형태의 secret pattern 미검출
- `application.yml`, `.env`가 보존된 Git 이력 없음

## Docker 환경 문제로 미실행

### Testcontainers 통합 테스트

실패한 테스트:

- `RedisMenuVoteRepositoryIntegrationTest`
- `RedisFinalMenuVoteRepositoryIntegrationTest`
- `RedisFinalMenuVoteExpirationIntegrationTest`
- `RedisProcessedEventStoreIntegrationTest`

공통 원인:

```text
Previous attempts to find a Docker environment failed.
```

테스트 assertion 실패가 아니라 Testcontainers의 Redis container 초기화 이전에 중단됐습니다.

### Docker Compose 검증

현재 WSL에서 `docker` 명령을 찾을 수 없어 다음 검증은 실행하지 못했습니다.

- `docker compose config`
- `docker compose up --build`
- 빈 MySQL volume에서 초기 SQL 적용
- API healthcheck

## 공개 저장소에서의 최종 확인

새 GitHub 저장소에 push한 뒤 GitHub Actions에서 다음 명령이 green인지 확인해야 합니다.

```bash
./gradlew clean test :api:bootJar --no-daemon --console=plain
```

Docker Desktop WSL integration을 활성화한 뒤에는 로컬에서도 같은 명령과 `docker compose up --build`를 다시 실행합니다.
