// k6 checkout load test.
//
// setup() lists one item with STOCK units, then VUS virtual users place 1-unit orders as fast as
// they can for DURATION. A small share of requests are retried with the same Idempotency-Key to
// check that a retry never buys twice.
//
// Every order the API confirms (HTTP 201, not a replay) is logged as "CONFIRMED <id>" so that
// verify.py can check each one still exists after a crash.
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const ORDER = __ENV.ORDER_URL || 'http://order-service:8082';
const CATALOG = __ENV.CATALOG_URL || 'http://catalog-service:8081';
const STOCK = parseInt(__ENV.STOCK || '1000000');
const RETRY_SHARE = parseFloat(__ENV.RETRY_SHARE || '0.03');

export const options = {
  scenarios: {
    checkout: {
      executor: 'constant-vus',
      vus: parseInt(__ENV.VUS || '100'),
      duration: __ENV.DURATION || '60s',
    },
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    checks: ['rate==1'],
  },
};

const confirmed = new Counter('orders_confirmed');
const outOfStock = new Counter('orders_out_of_stock');
const paymentFailed = new Counter('orders_payment_failed');
const unavailable = new Counter('orders_unavailable');   // 503, 202 or network error: outcome settled later
const replays = new Counter('idempotent_replays');

const json = { headers: { 'Content-Type': 'application/json' } };

export function setup() {
  const seller = http.post(`${CATALOG}/sellers`, JSON.stringify({ name: 'Load test seller' }), json).json();
  const item = http.post(`${CATALOG}/items`, JSON.stringify({
    sellerId: seller.id, name: 'Flash sale ticket', category: 'tickets', condition: 'NEW',
    priceCents: 2500, keywords: ['loadtest'], quantity: STOCK,
  }), json).json();
  console.log(`SKU ${item.sku}`);
  return { sku: item.sku };
}

function order(sku, key) {
  return http.post(`${ORDER}/orders`, JSON.stringify({ sku, qty: 1 }), {
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key },
    tags: { name: 'POST /orders' },
    timeout: '30s',
  });
}

export default function (data) {
  const key = `vu${__VU}-it${__ITER}-${Date.now()}`;
  const res = order(data.sku, key);

  switch (res.status) {
    case 201:
      confirmed.add(1);
      console.log(`CONFIRMED ${res.json('id')}`);
      break;
    case 409: outOfStock.add(1); break;
    case 402: paymentFailed.add(1); break;
    default: unavailable.add(1);
  }

  if (res.status === 201 && Math.random() < RETRY_SHARE) {
    const again = order(data.sku, key);
    replays.add(1);
    check(again, {
      'no double purchase': (r) => r.status === 201 && r.json('id') === res.json('id')
        && r.headers['Idempotent-Replayed'] === 'true',
    });
  }
}

export function handleSummary(data) {
  return {
    stdout: textSummary(data),
    '/out/summary.json': JSON.stringify(data, null, 2),
  };
}

function textSummary(data) {
  const d = data.metrics['http_req_duration{name:POST /orders}'] || data.metrics.http_req_duration;
  const c = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
  const reqs = data.metrics.http_reqs.values;
  return `
checkout: ${reqs.count} requests, ${reqs.rate.toFixed(1)} req/s
  confirmed=${c('orders_confirmed')} out_of_stock=${c('orders_out_of_stock')} payment_failed=${c('orders_payment_failed')} unavailable=${c('orders_unavailable')} replays=${c('idempotent_replays')}
  POST /orders latency ms: avg=${d.values.avg.toFixed(1)} p50=${d.values.med.toFixed(1)} p95=${d.values['p(95)'].toFixed(1)} p99=${d.values['p(99)'].toFixed(1)} max=${d.values.max.toFixed(1)}
`;
}
