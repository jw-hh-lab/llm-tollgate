# k6 부하 테스트 (초안)

일정표 9~10주차 "k6 부하 테스트(가짜 LLM)" 용 스크립트입니다. 진짜 LLM을 부르면 돈이 들고 공급자 속도에 결과가 흔들리므로, 게이트웨이는 **가짜 LLM(fake-llm)** 을 보게 해 두고 잽니다.

| 파일 | 무엇을 재나 |
| --- | --- |
| `chat.js` | 한 번에 받기. 초당 요청 수를 올리며 p95 응답 시간과 오류율 |
| `stream.js` | 스트리밍 동시 접속. 동시 스트림 수를 올리며 첫 글자까지 시간, 끝까지 시간, 완료율 |
| `lib.js` | 공통: 테스트 고객 만들기, 매번 다른 질문(캐시 회피), 인증 헤더 |

## 측정 전에 꼭 맞출 것

1. **가짜 LLM 모드:** 게이트웨이 `GEMINI_BASE_URL=http://fake-llm:9090` (배포 서버 기본값). 가짜 LLM 기본 응답은 첫 조각 300ms + 조각 20개 × 50ms ≈ 1.3초이고, `FAKE_LLM_*` 환경 변수로 바꿀 수 있습니다.
2. **사용량 제한 풀기:** 고객별 분당 60회, 하루 5,000회 제한에 걸리면 429만 잔뜩 나옵니다. 측정할 때만 게이트웨이에 `RATE_LIMIT_PER_MINUTE=1000000`, `RATE_LIMIT_PER_DAY=100000000`을 줍니다.
3. **캐시 피하기:** 스크립트가 질문을 매번 다르게 만듭니다. 같은 질문을 보내면 캐시가 답해서 LLM 호출 없이 끝나 숫자가 좋게 나옵니다.
4. **예비 모델 끄기:** 가짜 LLM이 느려졌을 때 진짜 Bedrock으로 넘어가지 않게 `LLM_FALLBACK_MODEL=`(빈 값).
5. **고객 여러 명:** 기본 20명을 만들어 돌려 씁니다(`CUSTOMERS`). 고객 한 명에 몰리면 잔액 행 경합(11/22 측정: 2.4~2.7배 느려짐)이 섞여서, 서버 한계가 아니라 그 경합을 재게 됩니다.

## 실행

```bash
# 배포 서버: /admin은 밖에 안 열려 있어서 관리자 API만 port-forward
kubectl -n tollgate port-forward deploy/gateway 18080:8080

k6 run \
  -e BASE_URL=https://<CloudFront 주소> \
  -e ADMIN_URL=http://localhost:18080 \
  -e ADMIN_TOKEN=<SSM /llm-tollgate/dev/admin-token> \
  -e MAX_STREAMS=400 \
  loadtest/k6/stream.js
```

로컬에서는 `fake-llm`과 게이트웨이(local 프로필)를 띄우고 `BASE_URL=http://localhost:8080`, `ADMIN_TOKEN=local-admin`으로 돌리면 됩니다. 이미 만든 키를 쓰려면 `ADMIN_TOKEN` 대신 `API_KEYS=key1,key2,...`.

## 비교할 것 (일정표 9~10주차)

같은 시나리오를 설정 하나만 바꿔 두 번씩 돌리고 `docs/results/`에 표로 남깁니다.

| 비교 | 바꾸는 것 | 기대 |
| --- | --- | --- |
| 가상 스레드 끄기 / 켜기 | `SPRING_THREADS_VIRTUAL_ENABLED=false` / `true` | 끄면 동시 스트림 200개 근처에서 첫 글자 시간이 튀고, 켜면 더 버팀 |
| 토큰마다 / 50ms 모아 보내기 | `STREAM_BATCH_INTERVAL=0ms` / `50ms` | 모으면 `stream_delta_events`가 줄고 CPU가 줄어듦. 첫 글자 시간은 그대로여야 함 |
| Nginx 요청 제한 전후 | (종완) ingress 설정 | 제한을 넘는 요청이 앱까지 안 오는지 |

함께 볼 Grafana 지표: `tollgate_stream_active`(동시 스트림 수), `tollgate_llm_first_token_seconds`(p95), `hikaricp_connections_pending`(DB 커넥션 대기), JVM 힙.

## 주의

- k6는 SSE를 조각마다 읽지 못하고 끝까지 받은 뒤 본문을 줍니다. 게이트웨이는 첫 글자가 올 때까지 응답 헤더를 보내지 않으므로, `timings.waiting`(첫 바이트까지)을 첫 글자 시간으로 씁니다.
- 테스트 고객에게는 크레딧 1억을 충전합니다. 개발 서버 DB에 고객이 쌓이니, 측정 뒤 아래 SQL로 정리합니다.

## 측정 뒤 테스트 고객 정리

스크립트가 만드는 고객 이름은 모두 `k6-<실행 시각>-<번호>`입니다. 지우기 전에 **백업을 한 번 뜨고**(종완), 먼저 개수를 확인합니다.

```sql
SELECT COUNT(*) FROM customer WHERE name LIKE 'k6-%';
```

외래 키가 걸린 표부터 지우고 마지막에 고객을 지웁니다. 하나라도 실패하면 `ROLLBACK`.

```sql
START TRANSACTION;
CREATE TEMPORARY TABLE k6_ids AS SELECT id FROM customer WHERE name LIKE 'k6-%';
DELETE FROM idempotency_key  WHERE customer_id IN (SELECT id FROM k6_ids);
DELETE FROM llm_call_log     WHERE customer_id IN (SELECT id FROM k6_ids);
DELETE FROM credit_ledger    WHERE customer_id IN (SELECT id FROM k6_ids);
DELETE FROM daily_settlement WHERE customer_id IN (SELECT id FROM k6_ids);
DELETE FROM credit_account   WHERE customer_id IN (SELECT id FROM k6_ids);
DELETE FROM api_key          WHERE customer_id IN (SELECT id FROM k6_ids);
DELETE FROM customer         WHERE id IN (SELECT id FROM k6_ids);
COMMIT;
DROP TEMPORARY TABLE k6_ids;
```

- `daily_settlement`(정산 배치, #24)가 아직 없는 DB에서는 그 줄만 빼고 돌립니다.
- `settlement_day`의 하루 합계(요청 수 등)에는 측정 트래픽이 그대로 남습니다. 이미 끝난 날을 다시 정산하지는 않으므로, 측정한 날은 숫자가 크게 보인다는 것만 기억해 둡니다.
- Redis의 사용량 카운터와 응답 캐시는 각각 하루, 24시간 뒤 저절로 사라져서 따로 지우지 않아도 됩니다.
- 아직 실제로 돌려 보지 않은 초안입니다. 처음 돌릴 때 숫자 기준(thresholds)을 결과에 맞게 고칩니다.
