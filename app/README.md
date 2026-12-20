# app (게이트웨이 애플리케이션)

여러 서비스의 LLM 호출을 대신 받아 인증, 크레딧 차감, LLM 호출을 처리하는 게이트웨이입니다.
인증, 크레딧 예약·정산, 스트리밍, 멱등성, 사용량 제한, 캐시, 예비 모델 전환, 일별 정산까지 구현되어 있습니다. 남은 일은 맨 아래에 있습니다.

| 모듈 | 설명 | 포트 |
| --- | --- | --- |
| `gateway` | 게이트웨이 본체 (Spring Boot 3.4, Java 21) | 8080 앱, 8081 관리용 |
| `fake-llm` | Gemini와 같은 형식으로 응답하는 가짜 LLM 서버 (부하 테스트용) | 9090 |

## 로컬에서 실행하기 (MySQL·Docker 없이)

모든 명령은 `app/` 폴더에서 실행합니다. JDK 21이 필요합니다. `local` 프로필은 H2 메모리 DB와 가짜 LLM 서버를 씁니다.

```bash
./gradlew :fake-llm:bootRun
```

```bash
./gradlew :gateway:bootRun --args='--spring.profiles.active=local'
```

고객을 만들고 호출해 봅니다. 한글이 든 본문은 UTF-8 파일로 보내야 Windows Git Bash에서 깨지지 않습니다.

```bash
curl -X POST localhost:8080/admin/customers -H 'X-Admin-Token: local-admin' -H 'Content-Type: application/json' -d '{"name":"recipe-app","initial_credits":100000}'
```

```bash
curl -X POST localhost:8080/v1/chat/completions -H "Authorization: Bearer gw_발급받은키" -H 'Content-Type: application/json' -d '{"messages":[{"role":"user","content":"hello"}],"max_tokens":200}'
```

테스트: `./gradlew test` (대부분 H2와 테스트용 가짜 서버로 돌고, 아래 테스트만 Docker가 필요합니다)

- 이름이 `MySqlTest`로 끝나는 테스트 3개 클래스와 `RedisFeaturesTest`는 Docker로 실제 MySQL 8.4와 Redis를 띄웁니다. Docker가 없으면 이 테스트들만 건너뜁니다.
- `CreditConcurrencyMySqlTest`는 동시 요청 100~300개에서 잔액이 맞는지 검증합니다. 측정 결과는 `gateway/build/reports/concurrency/mysql-credit.md`, 정리본은 `docs/results/`에 있습니다.
- "건너뜀(skipped)"도 실패처럼 확인하세요. Docker는 켜져 있는데 건너뛰었다면 Testcontainers와 Docker 버전이 안 맞는 것입니다.
- PR과 main merge 때는 GitHub Actions(`.github/workflows/test.yml`)가 같은 테스트를 돌립니다. 건너뛴 테스트가 하나라도 있으면 실패로 처리하고, 결과 표는 실행 기록의 Summary에 나옵니다.

### 로컬에서 실제 Gemini 부르기

`app/gateway/.env` 파일을 만들고 아래 두 줄을 적은 뒤 게이트웨이를 다시 띄웁니다. 이 파일이 없으면 가짜 LLM 서버(9090)를 씁니다.

```properties
GEMINI_BASE_URL=https://generativelanguage.googleapis.com
GEMINI_API_KEY=여기에_본인_키
```

- `.env`는 저장소 `.gitignore`에 들어 있어 깃에 올라가지 않습니다. 커밋 전에 `git status`에 `.env`가 보이지 않는지 한 번 더 확인합니다.
- 키는 이 파일 말고 코드, `application*.yml`, 노션, 채팅 어디에도 적지 않습니다.
- 배포 서버의 키는 SSM Parameter Store에 넣고 `GEMINI_API_KEY` 환경 변수로 주입합니다(종완).

## API 요약

| 메서드 | 경로 | 인증 | 설명 |
| --- | --- | --- | --- |
| POST | `/v1/chat/completions` | `Authorization: Bearer gw_...` | LLM 호출. `stream: true`면 SSE 스트리밍(`data: {"delta"}` 조각 → `data: {"done": true, 사용량·차감액}`, 도중 실패는 `event: error`), 아니면 한 번에 받기. `Idempotency-Key` 헤더를 보내면 같은 키는 한 번만 처리·차감하고, 다시 보내면 저장된 응답을 `Idempotent-Replayed: true` 헤더와 함께 돌려줌 (24시간 보관) |
| GET | `/v1/credits` | API 키 | 잔액 조회 |
| POST | `/admin/customers` | `X-Admin-Token` | 고객 생성 + API 키 발급 (키 원문은 이 응답에서만 보임) |
| POST | `/admin/customers/{id}/api-keys` | `X-Admin-Token` | API 키 추가 발급 |
| POST | `/admin/customers/{id}/credits` | `X-Admin-Token` | 크레딧 충전 |
| GET | `/admin/settlements/{yyyy-MM-dd}` | `X-Admin-Token` | 일별 정산 결과 (고객별 차감·충전 합계, 원장과 호출 기록 불일치 수). 날짜는 DB 시계(UTC) 기준이라 `2026-11-30` 정산은 한국 시간 11/30 09:00 ~ 12/01 09:00. 서버가 켜지고 1분 뒤와 그 뒤 1시간마다 어제까지 밀린 날을 처리 |

오류는 항상 `{"error": {"code", "message", "request_id"}}` 모양입니다.

| 상황 | 상태 코드 | code |
| --- | --- | --- |
| 키 없음·잘못됨 | 401 | `invalid_api_key` |
| 크레딧 부족 | 402 | `insufficient_credits` |
| 고객별 분당·하루 호출 한도 초과 (`Retry-After` 헤더에 기다릴 초) | 429 | `rate_limited` |
| 요청 형식 오류 | 400 | `invalid_request` |
| LLM 실패 (예약액 전액 환불). 스트리밍도 첫 글자 전 실패는 이 응답 | 503 | `all_models_unavailable` |
| 스트리밍 도중 LLM이 멈추거나 실패 (전액 환불) | 200 + `event: error` | `upstream_stalled`, `upstream_failed` |
| 같은 `Idempotency-Key` 요청이 아직 처리 중 | 409 | `idempotency_in_progress` (잠시 후 같은 키로 다시 보내면 결과를 받음) |
| 같은 `Idempotency-Key`로 다른 내용을 보냄 | 422 | `idempotency_key_reused` |

## 설정값 목록 (종완: 실제 값은 SSM에)

| 환경 변수 | 비밀값 | 기본값 | 설명 |
| --- | --- | --- | --- |
| `SPRING_PROFILES_ACTIVE` | | | 배포 시 `prod` (JSON 로그) |
| `DB_URL` | | `jdbc:mysql://localhost:3306/tollgate` | MySQL 주소 |
| `DB_USERNAME` | | `tollgate` | |
| `DB_PASSWORD` | 예 | | |
| `ADMIN_TOKEN` | 예 | (비어 있으면 관리자 API 전부 막힘) | 관리자 API 토큰 |
| `GEMINI_API_KEY` | 예 | | Gemini 키 |
| `GEMINI_BASE_URL` | | `https://generativelanguage.googleapis.com` | **가짜 LLM 스위치**: `http://fake-llm:9090`으로 바꾸면 비용 0 |
| `LLM_PRIMARY_MODEL` | | `gemini-3.1-flash-lite` | 1순위 모델. 단가표(`tollgate.pricing`)에 있는 모델만 쓸 수 있음 |
| `STREAM_BATCH_INTERVAL` | | `0ms` | 스트리밍 조각을 이 시간 동안 모아 한 번에 보냄. `0ms`면 받는 대로 바로 (첫 조각은 항상 바로) |
| `LLM_FALLBACK_MODEL` | | `nova-micro` (local 프로필은 빈 값) | 모델을 고르지 않은 요청이 1순위 모델에서 첫 글자 전에 실패하면 한 번 더 시도할 모델. 빈 값이면 전환 안 함 |
| `BEDROCK_REGION` | | `ap-northeast-2` | 예비 모델을 부를 Bedrock 리전. 인증은 EC2 역할(키 없음) |
| `BEDROCK_NOVA_MICRO_MODEL_ID` | | `apac.amazon.nova-micro-v1:0` | Nova Micro의 Bedrock 모델 ID (서울은 교차 리전 추론 프로필) |
| `LLM_FIRST_TOKEN_TIMEOUT` | | `10s` | 첫 토큰 대기 |
| `LLM_IDLE_TIMEOUT` | | `15s` | 조각 사이 대기 |
| `REDIS_HOST` / `REDIS_PORT` | | `localhost` / `6379` | 클러스터 안에서는 `redis` / `6379` |
| `TOLLGATE_REDIS_ENABLED` | | `true` | `false`면 사용량 제한·캐시 없이 동작. Redis가 죽어 있어도 요청은 처리됨(제한·캐시만 건너뜀) |
| `RATE_LIMIT_PER_MINUTE` / `RATE_LIMIT_PER_DAY` | | `60` / `5000` | 고객별 한도. IP 단위 제한은 Nginx |

가짜 LLM 서버: `FAKE_LLM_FIRST_TOKEN_DELAY`(300ms), `FAKE_LLM_CHUNK_DELAY`(50ms), `FAKE_LLM_CHUNKS`(20), `FAKE_LLM_TOKENS_PER_CHUNK`(5), `FAKE_LLM_STALL_DURATION`(60s).
프롬프트에 `#fail500`, `#fail429`, `#slow`(첫 토큰 30초), `#stall`(조각 2개 후 멈춤), `#nousage`를 넣으면 장애를 재현합니다.

헬스체크(8081): `/actuator/health/liveness`, `/actuator/health/readiness`(DB 포함, LLM 제외), 지표 `/actuator/prometheus`.

## Docker 이미지 (`app/` 폴더에서)

개발 서버는 x86(m7i-flex.large)이라 기본 빌드를 씁니다. Apple Silicon Mac처럼 ARM 컴퓨터에서 빌드할 때만 `docker buildx build --platform linux/amd64`로 바꿉니다.

```bash
docker build -t llm-tollgate-gateway .
```

```bash
docker build --build-arg MODULE=fake-llm -t llm-tollgate-fake-llm .
```

쿠버네티스에 올릴 때는 컨테이너 `resources.limits.memory`를 꼭 지정합니다. JVM이 그 한도의 75%를 힙으로 쓰기 때문에, 한도가 없으면 서버 전체 메모리(8GB)를 기준으로 잡습니다.

## 남은 일 (2026-12-20)

- **가상 스레드:** 코드는 준비됐지만 꺼 두었습니다. `SPRING_THREADS_VIRTUAL_ENABLED=true`로 켜며, k6로 켜기 전후를 비교한 뒤 결정합니다.
- **스트리밍 조각 모아 보내기:** `STREAM_BATCH_INTERVAL`이 기본 `0ms`(꺼짐)입니다. `50ms`와 비교 측정한 뒤 결정합니다.
- **예비 모델:** 배포 서버에서 실제 Bedrock 호출(`fallback_used: true`)을 아직 확인하지 않았습니다.
- **일별 정산:** 배포 서버에서 첫 정산 결과를 아직 확인하지 않았습니다.
