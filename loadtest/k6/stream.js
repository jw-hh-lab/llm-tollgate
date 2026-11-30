// 스트리밍 동시 접속 한계.
// 동시 스트림 수(가상 사용자 수)를 단계별로 올리면서 첫 글자까지 시간과 끝까지 시간이 어떻게 변하는지 본다.
// 스트림 하나가 요청 스레드 하나를 끝까지 잡기 때문에, 가상 스레드를 끄면 Tomcat 스레드 수(200) 근처에서
// 대기열이 생겨 첫 글자 시간이 튀는지, 켜면 사라지는지가 핵심 비교다.
//
// 첫 글자까지 시간: 게이트웨이는 첫 글자가 올 때까지 응답 헤더를 보내지 않으므로,
// k6의 timings.waiting(요청을 보내고 첫 바이트를 받을 때까지)이 곧 첫 글자 시간이다.
//
// 실행 예: k6 run -e BASE_URL=http://localhost:8080 -e ADMIN_TOKEN=local-admin -e MAX_STREAMS=400 loadtest/k6/stream.js
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { BASE_URL, prepareKeys, keyFor, body, headers } from './lib.js';

const MAX = Number(__ENV.MAX_STREAMS || 300);

const firstToken = new Trend('stream_first_token_ms', true);
const total = new Trend('stream_total_ms', true);
const deltas = new Trend('stream_delta_events');
const completed = new Rate('stream_completed');
const errorEvents = new Counter('stream_error_events');

export const options = {
  scenarios: {
    streams: {
      executor: 'ramping-vus',
      startVUs: 10,
      stages: [
        { target: Math.floor(MAX / 4), duration: '30s' },
        { target: Math.floor(MAX / 2), duration: '30s' },
        { target: MAX, duration: '1m' },
        { target: MAX, duration: '1m' },
        { target: 0, duration: '15s' },
      ],
      gracefulRampDown: '30s',
    },
  },
  thresholds: {
    stream_completed: ['rate>0.99'],
    stream_first_token_ms: ['p(95)<1500'], // 가짜 LLM 첫 조각 300ms 기준
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { keys: prepareKeys() };
}

export default function (data) {
  // k6는 SSE를 조각마다 읽지 못하고 끝까지 받은 뒤 본문을 준다. 그래서 첫 글자 시간은 timings.waiting으로 잰다
  const res = http.post(`${BASE_URL}/v1/chat/completions`, body(true), {
    headers: headers(keyFor(data.keys)),
    timeout: '90s',
  });

  const text = res.body || '';
  const done = text.includes('"done":true');
  const errored = text.includes('event: error');
  completed.add(res.status === 200 && done);
  if (errored) {
    errorEvents.add(1);
  }
  if (res.status === 200) {
    firstToken.add(res.timings.waiting);
    total.add(res.timings.duration);
    deltas.add((text.match(/"delta":/g) || []).length);
  }
  check(res, {
    '200 응답': (r) => r.status === 200,
    'done 이벤트로 끝남': () => done,
  });
}
