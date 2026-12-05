// Live-stock fan-out test (ARCHITECTURE.md §24): VIEWERS open pages watch one sale over Server-Sent Events while
// BUYS buyers each take a unit, one every 1.5 s. Every viewer must see every change; the script reports how fast.
//
// Needs docker-compose.loadtest.yml (load-test tokens, no per-IP stream limit) and LOADTEST_JWT_SECRET.
// Runs on Node 18+ (built-in fetch), e.g. without installing Node:
//   set -a; . ./.env; set +a
//   docker run --rm --network host -e LOADTEST_JWT_SECRET -e NODE_EXTRA_CA_CERTS=/tls/ca.crt \
//     -v "$PWD/loadtest:/scripts:ro" -v "$PWD/infra/tls:/tls:ro" node:22-alpine node /scripts/stock-stream.mjs
// The local certificate is verified against infra/tls/ca.crt (NODE_EXTRA_CA_CERTS), not skipped.

import crypto from 'node:crypto';

const BASE_URL = process.env.BASE_URL || 'https://localhost:8443';
const SALE_ID = process.env.SALE_ID || '1';
const VIEWERS = Number(process.env.VIEWERS || 2000);
const BUYS = Number(process.env.BUYS || 10);
// WATCH_SECONDS > 0: buy nothing, just watch that long (e.g. while flash-sale.js runs a buy burst), then check that
// every viewer is still connected and ended on the same, final value.
const WATCH_SECONDS = Number(process.env.WATCH_SECONDS || 0);
const SECRET = process.env.LOADTEST_JWT_SECRET;
if (!SECRET || SECRET.length < 32) {
  console.error('Set LOADTEST_JWT_SECRET (32+ characters, same value as in .env)');
  process.exit(2);
}

const b64url = (buf) => Buffer.from(buf).toString('base64url');
function tokenFor(userId) {
  const now = Math.floor(Date.now() / 1000);
  const header = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const payload = b64url(JSON.stringify({
    iss: 'stockrush-loadtest', aud: 'stockrush-api', sub: userId, iat: now, exp: now + 300,
    realm_access: { roles: ['buyer'] },
  }));
  const signature = crypto.createHmac('sha256', SECRET).update(`${header}.${payload}`).digest('base64url');
  return `${header}.${payload}.${signature}`;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const percentile = (sorted, p) => (sorted.length ? sorted[Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)] : NaN);

/** One open page: a stream whose every value is recorded with the time it arrived. */
function openViewer() {
  const viewer = { status: null, values: [], controller: new AbortController() };
  viewer.ready = fetch(`${BASE_URL}/sales/${SALE_ID}/stock/stream`, {
    headers: { Accept: 'text/event-stream' },
    signal: viewer.controller.signal,
  }).then(async (res) => {
    viewer.status = res.status;
    if (res.status !== 200) return;
    const decoder = new TextDecoder();
    let buffer = '';
    (async () => {
      try {
        for await (const chunk of res.body) {
          buffer += decoder.decode(chunk, { stream: true });
          let end;
          while ((end = buffer.indexOf('\n\n')) >= 0) {
            const message = buffer.slice(0, end);
            buffer = buffer.slice(end + 2);
            const data = message.split('\n').find((l) => l.startsWith('data:'));
            if (data) viewer.values.push({ at: performance.now(), stock: JSON.parse(data.slice(5)).stock });
          }
        }
      } catch { /* aborted at the end */ }
    })();
  }).catch((e) => { viewer.status = `error: ${e.cause?.code || e.message}`; });
  return viewer;
}

console.log(`opening ${VIEWERS} viewers on sale ${SALE_ID} …`);
const t0 = performance.now();
const viewers = [];
for (let i = 0; i < VIEWERS; i++) {
  viewers.push(openViewer());
  if (i % 200 === 199) await sleep(100); // ramp up instead of one TLS handshake storm
}
await Promise.all(viewers.map((v) => v.ready));
const statuses = {};
viewers.forEach((v) => { statuses[v.status] = (statuses[v.status] || 0) + 1; });
const live = viewers.filter((v) => v.status === 200);
for (let i = 0; i < 100 && live.some((v) => v.values.length === 0); i++) await sleep(100);
const initial = live.length ? live[0].values[0]?.stock : undefined;
console.log(`opened in ${Math.round(performance.now() - t0)} ms: ${JSON.stringify(statuses)}; opening stock ${initial}`);
if (WATCH_SECONDS > 0) {
  console.log(`watching for ${WATCH_SECONDS} s …`);
  await sleep(WATCH_SECONDS * 1000);
  const finals = {};
  live.forEach((v) => { const last = v.values.at(-1)?.stock; finals[last] = (finals[last] || 0) + 1; });
  const updates = live.map((v) => v.values.length).sort((a, b) => a - b);
  viewers.forEach((v) => v.controller.abort());
  console.log(`summary: ${JSON.stringify({ viewers: live.length, refused: VIEWERS - live.length,
    lastValueSeen: finals, updatesPerViewer: { min: updates[0], median: updates[updates.length >> 1], max: updates.at(-1) } })}`);
  process.exit(Object.keys(finals).length === 1 ? 0 : 1);
}
if (!live.length || initial === undefined || initial < BUYS) {
  console.error('need live viewers and at least BUYS units in stock (reset the sale first)');
  process.exit(1);
}

const perBuy = [];
for (let k = 1; k <= BUYS; k++) {
  const userId = `00000000-0000-4000-8000-${crypto.randomBytes(6).toString('hex')}`;
  const started = performance.now();
  const res = await fetch(`${BASE_URL}/sales/${SALE_ID}/buy`, {
    method: 'POST', headers: { Authorization: `Bearer ${tokenFor(userId)}` },
  });
  if (res.status !== 202) {
    console.error(`buy ${k} got ${res.status}`);
    process.exit(1);
  }
  await sleep(1500);
  const target = initial - k;
  const delays = [];
  let missed = 0;
  for (const v of live) {
    const seen = v.values.find((x) => x.stock <= target && x.at >= started);
    if (seen) delays.push(seen.at - started); else missed++;
  }
  delays.sort((a, b) => a - b);
  perBuy.push({ k, delivered: delays.length, missed, p50: percentile(delays, 0.5), p95: percentile(delays, 0.95), max: delays.at(-1) });
}
viewers.forEach((v) => v.controller.abort());

const all = perBuy.flatMap((b) => [b.p95]);
const delivered = perBuy.reduce((n, b) => n + b.delivered, 0);
const expected = live.length * BUYS;
const ms = (x) => (Number.isFinite(x) ? `${x.toFixed(0)} ms` : 'n/a');
for (const b of perBuy) {
  console.log(`buy ${String(b.k).padStart(2)}: ${b.delivered}/${live.length} viewers, p50 ${ms(b.p50)}, p95 ${ms(b.p95)}, max ${ms(b.max)}`);
}
const summary = {
  viewers: live.length,
  refused: VIEWERS - live.length,
  buys: BUYS,
  deliveries: `${delivered}/${expected}`,
  worstP95ms: Math.round(Math.max(...all.filter(Number.isFinite))),
  worstMaxMs: Math.round(Math.max(...perBuy.map((b) => b.max).filter(Number.isFinite))),
};
console.log(`summary: ${JSON.stringify(summary)}`);
process.exit(delivered === expected ? 0 : 1);
