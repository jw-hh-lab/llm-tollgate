// k6 스크립트 공통 부분: 접속 정보, 고객 준비, 요청 본문
import http from 'k6/http';
import exec from 'k6/execution';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const ADMIN_URL = __ENV.ADMIN_URL || BASE_URL; // 배포 서버는 /admin이 밖에 안 열려 있어서 port-forward 주소를 따로 준다
const ADMIN_TOKEN = __ENV.ADMIN_TOKEN || '';
const CUSTOMERS = Number(__ENV.CUSTOMERS || 20);

/**
 * 테스트용 고객을 만든다. API_KEYS(쉼표로 구분)를 주면 그걸 그대로 쓴다.
 * 고객을 여러 명 쓰는 이유: 고객별 사용량 제한(기본 분당 60회)에 막히지 않게 하고,
 * 고객 한 명의 잔액 행에 몰리는 경합(11/22 측정: 2.4~2.7배 느려짐)과 섞이지 않게 하려고.
 */
export function prepareKeys() {
  if (__ENV.API_KEYS) {
    return __ENV.API_KEYS.split(',').map((k) => k.trim()).filter(Boolean);
  }
  if (!ADMIN_TOKEN) {
    throw new Error('API_KEYS 또는 ADMIN_TOKEN이 필요합니다');
  }
  const runId = Date.now();
  const keys = [];
  for (let i = 0; i < CUSTOMERS; i++) {
    const res = http.post(`${ADMIN_URL}/admin/customers`,
      JSON.stringify({ name: `k6-${runId}-${i}`, initial_credits: 100000000 }),
      { headers: { 'Content-Type': 'application/json', 'X-Admin-Token': ADMIN_TOKEN } });
    if (res.status !== 201) {
      throw new Error(`고객 생성 실패 ${res.status} ${res.body}`);
    }
    keys.push(res.json('api_key'));
  }
  return keys;
}

/** 가상 사용자마다 고객을 하나씩 돌려 가며 쓴다 */
export function keyFor(keys) {
  return keys[(exec.vu.idInTest - 1) % keys.length];
}

/**
 * 요청 본문. 질문을 매번 다르게 만들어 응답 캐시에 걸리지 않게 한다 (캐시 적중은 LLM을 안 불러서 측정이 왜곡됨).
 */
export function body(stream) {
  const unique = `${exec.vu.idInTest}-${exec.vu.iterationInScenario}-${Date.now()}`;
  return JSON.stringify({
    messages: [{ role: 'user', content: `부하 테스트 질문 ${unique}` }],
    max_tokens: 100,
    stream,
  });
}

export function headers(key) {
  return { 'Content-Type': 'application/json', Authorization: `Bearer ${key}` };
}
