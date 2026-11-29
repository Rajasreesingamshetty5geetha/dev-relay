// Signed webhook load test for DevRelay.
//
// Usage:
//   k6 run -e WORKFLOW_ID=<uuid> -e WEBHOOK_SECRET=<secret> loadtest/webhooks.js
//
// Optional environment variables:
//   BASE_URL     engine base URL                         (default http://localhost:8098)
//   TARGET_RPS   requests per second to ramp up to       (default 50)
//   RAMP         ramp-up duration                        (default 1m)
//   HOLD         time to hold TARGET_RPS                 (default 2m)
//   DUP_RATE     share of requests reusing an earlier key (default 0.1)
//   MAX_VUS      upper bound for virtual users           (default 300)
//
// Each new order gets a fresh orderId. About DUP_RATE of requests resend an earlier body
// unchanged (same orderId, same signature), which the engine must answer with
// 200 {duplicate:true} and must not turn into a second execution.

import http from 'k6/http';
import crypto from 'k6/crypto';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8098').replace(/\/+$/, '');
const WORKFLOW_ID = __ENV.WORKFLOW_ID;
const SECRET = __ENV.WEBHOOK_SECRET;
const TARGET_RPS = Number(__ENV.TARGET_RPS || 50);
const RAMP = __ENV.RAMP || '1m';
const HOLD = __ENV.HOLD || '2m';
const DUP_RATE = Number(__ENV.DUP_RATE || 0.1);
const MAX_VUS = Number(__ENV.MAX_VUS || 300);

if (!WORKFLOW_ID || !SECRET) {
  throw new Error('Set WORKFLOW_ID and WEBHOOK_SECRET, for example: k6 run -e WORKFLOW_ID=... -e WEBHOOK_SECRET=... loadtest/webhooks.js');
}

export const options = {
  discardResponseBodies: false,
  scenarios: {
    webhooks: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: Math.min(50, MAX_VUS),
      maxVUs: MAX_VUS,
      stages: [
        { target: TARGET_RPS, duration: RAMP },
        { target: TARGET_RPS, duration: HOLD },
        { target: 0, duration: '15s' },
      ],
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{kind:new}': ['p(95)<300'],
    webhook_accepted_ok: ['rate>0.99'],
    duplicate_detected: ['rate>0.99'],
  },
};

const accepted = new Rate('webhook_accepted_ok');
const duplicateDetected = new Rate('duplicate_detected');
const duplicatesSent = new Counter('duplicates_sent');
const newOrders = new Counter('new_orders_sent');
const signMs = new Trend('sign_duration_ms', true);

const RUN = `${Date.now().toString(36)}-${Math.floor(Math.random() * 1e6).toString(36)}`;
const sent = [];
const MAX_REMEMBERED = 200;

function newBody() {
  const orderId = `lt-${RUN}-${__VU}-${__ITER}`;
  return JSON.stringify({
    orderId,
    amount: Math.round((10 + Math.random() * 190) * 100) / 100,
    email: `load+${__VU}@example.com`,
  });
}

function post(body, kind) {
  const t0 = Date.now();
  const signature = crypto.hmac('sha256', SECRET, body, 'hex');
  signMs.add(Date.now() - t0);
  return http.post(`${BASE_URL}/hooks/${WORKFLOW_ID}`, body, {
    headers: { 'Content-Type': 'application/json', 'X-DevRelay-Signature': `sha256=${signature}` },
    tags: { kind, name: 'POST /hooks/{workflowId}' },
  });
}

function json(res) {
  try {
    return res.json();
  } catch (e) {
    return {};
  }
}

export default function () {
  const reuse = sent.length > 0 && Math.random() < DUP_RATE;
  if (reuse) {
    const body = sent[Math.floor(Math.random() * sent.length)];
    const res = post(body, 'duplicate');
    duplicatesSent.add(1);
    const data = json(res);
    const ok = check(res, {
      'duplicate: 200': (r) => r.status === 200,
      'duplicate: flagged': () => data.duplicate === true,
      'duplicate: has executionId': () => typeof data.executionId === 'string',
    });
    duplicateDetected.add(ok);
    return;
  }

  const body = newBody();
  const res = post(body, 'new');
  newOrders.add(1);
  const data = json(res);
  const ok = check(res, {
    'new: 202': (r) => r.status === 202,
    'new: not duplicate': () => data.duplicate === false,
    'new: has executionId': () => typeof data.executionId === 'string',
  });
  accepted.add(ok);
  if (res.status >= 200 && res.status < 300) {
    sent.push(body);
    if (sent.length > MAX_REMEMBERED) sent.shift();
  }
}
