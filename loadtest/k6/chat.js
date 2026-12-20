// 한 번에 받기(stream=false) 처리량과 응답 시간.
// 초당 요청 수를 단계별로 올려서, 어디서부터 p95가 무너지거나 오류가 나는지 본다.
//
// 실행 예: k6 run -e BASE_URL=http://localhost:8080 -e ADMIN_TOKEN=local-admin loadtest/k6/chat.js
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE_URL, prepareKeys, keyFor, body, headers } from './lib.js';

const RPS = Number(__ENV.MAX_RPS || 100);
const statusCount = new Counter('gateway_status');

export const options = {
  scenarios: {
    ramp: {
      executor: 'ramping-arrival-rate',
      startRate: Math.max(1, Math.floor(RPS / 10)),
      timeUnit: '1s',
      preAllocatedVUs: 50,
      maxVUs: Number(__ENV.MAX_VUS || 500),
      stages: [
        { target: Math.floor(RPS / 2), duration: '30s' },
        { target: RPS, duration: '1m' },
        { target: RPS, duration: '1m' },
      ],
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    // 가짜 LLM 기본값(첫 조각 300ms + 조각 20개 × 50ms ≈ 1.3초)에 게이트웨이 처리 시간을 더한 기준
    http_req_duration: ['p(95)<2500'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { keys: prepareKeys() };
}

export default function (data) {
  const res = http.post(`${BASE_URL}/v1/chat/completions`, body(false), {
    headers: headers(keyFor(data.keys)),
    timeout: '60s',
  });
  statusCount.add(1, { status: String(res.status) });
  check(res, {
    '200 응답': (r) => r.status === 200,
    '차감 정보가 있음': (r) => r.status !== 200 || r.json('gateway.credits_charged') !== undefined,
  });
}
