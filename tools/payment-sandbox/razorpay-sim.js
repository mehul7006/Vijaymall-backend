#!/usr/bin/env node
/**
 * Razorpay simulator for the terminal. Zero dependencies, Node 18+.
 *
 *   node razorpay-sim.js serve      a fake Razorpay API (orders, payments, refunds) that also plays the customer: press a key to pay an
 *                                   order, and it posts the signed webhook to the backend exactly as Razorpay would.
 *   node razorpay-sim.js webhook    fire ONE signed webhook at the backend (use it with REAL Razorpay test keys, where Razorpay cannot reach
 *                                   your laptop, or to test a bad signature).
 *
 * serve options:   --port 8090  --key-id rzp_test_sim  --key-secret simsecret
 *                  --webhook-url http://127.0.0.1:8080/api/v1/payments/webhook/razorpay  --webhook-secret whsec_sim
 *                  --auto pay|fail   pay or fail every order 1 s after it is created (no keys needed)
 * webhook options: --url <as above>  --secret <webhook secret>  --event captured|failed  --order order_xxx  --amount <paise>
 *                  [--payment pay_xxx]  [--event-id evt_xxx]  [--bad-signature]
 *
 * The backend must be started with APP_PAYMENT_RAZORPAY_BASE_URL=http://<this address> (see deploy/docker-compose.sandbox.yml).
 * Status: this is the backend's reading of Razorpay's public API, not Razorpay. Razorpay's own test mode (free test keys) is the proper
 * check; use this to run offline, to script failures and to test webhooks.
 */
'use strict';
const http = require('http');
const crypto = require('crypto');

const args = process.argv.slice(2);
const cmd = args[0];
const opt = (name, dflt) => { const i = args.indexOf('--' + name); return i >= 0 && args[i + 1] !== undefined ? args[i + 1] : dflt; };
const rand = n => crypto.randomBytes(n).toString('base64').replace(/[^A-Za-z0-9]/g, '').slice(0, n).padEnd(n, 'x');
const sign = (body, secret) => crypto.createHmac('sha256', secret).update(body, 'utf8').digest('hex');
const c = { dim: s => `\x1b[2m${s}\x1b[0m`, g: s => `\x1b[32m${s}\x1b[0m`, r: s => `\x1b[31m${s}\x1b[0m`, b: s => `\x1b[1m${s}\x1b[0m` };
const log = s => console.log(`${c.dim(new Date().toTimeString().slice(0, 8))} ${s}`);
const rupees = p => 'Rs ' + (Number(p) / 100).toFixed(2);

function webhookBody(event, orderId, amount, paymentId) {
  const entity = { id: paymentId, entity: 'payment', amount: Number(amount), currency: 'INR', order_id: orderId,
    status: event === 'captured' ? 'captured' : 'failed', method: 'card' };
  if (event === 'failed') Object.assign(entity, { error_code: 'BAD_REQUEST_ERROR', error_description: 'Payment failed (simulated)' });
  return JSON.stringify({ entity: 'event', account_id: 'acc_sim', event: 'payment.' + event, contains: ['payment'], payload: { payment: { entity } }, created_at: Math.floor(Date.now() / 1000) });
}

async function sendWebhook({ url, secret, event, orderId, amount, paymentId, eventId, badSignature }) {
  const body = webhookBody(event, orderId, amount, paymentId || 'pay_' + rand(14));
  const sig = badSignature ? sign(body, secret + 'x') : sign(body, secret);
  const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json', 'x-razorpay-signature': sig, 'x-razorpay-event-id': eventId || 'evt_' + rand(14) }, body });
  return { status: res.status, text: await res.text(), body, sig };
}

// ---------- one-shot webhook ----------
if (cmd === 'webhook') {
  const need = ['url', 'secret', 'order', 'amount'].filter(k => !opt(k));
  if (need.length) { console.error('missing --' + need.join(' --')); process.exit(2); }
  sendWebhook({ url: opt('url'), secret: opt('secret'), event: opt('event', 'captured'), orderId: opt('order'), amount: opt('amount'),
    paymentId: opt('payment'), eventId: opt('event-id'), badSignature: args.includes('--bad-signature') })
    .then(r => { console.log(`HTTP ${r.status} ${r.text}`); process.exit(r.status < 300 ? 0 : 1); })
    .catch(e => { console.error('could not reach the backend: ' + e.message); process.exit(1); });
  return;
}
if (cmd !== 'serve') { console.log('usage: node razorpay-sim.js serve | webhook   (see the header of this file)'); process.exit(cmd ? 2 : 0); }

// ---------- fake Razorpay API ----------
const PORT = Number(opt('port', '8090'));
const KEY_ID = opt('key-id', 'rzp_test_sim');
const KEY_SECRET = opt('key-secret', 'simsecret');
const WH_URL = opt('webhook-url', 'http://127.0.0.1:8080/api/v1/payments/webhook/razorpay');
const WH_SECRET = opt('webhook-secret', 'whsec_sim');
const AUTO = opt('auto', '');
const orders = new Map();      // id -> {id, amount, receipt, status, payments:[]}
const refunds = [];            // {id, payment_id, amount, receipt, notes}
let lastEvent = null;

const send = (res, code, obj) => { const t = JSON.stringify(obj); res.writeHead(code, { 'Content-Type': 'application/json' }); res.end(t); };
const authOk = req => {
  const h = req.headers.authorization || '';
  if (!h.startsWith('Basic ')) return false;
  const [id, secret] = Buffer.from(h.slice(6), 'base64').toString('utf8').split(':');
  return id === KEY_ID && secret === KEY_SECRET;
};
const entityOrder = o => ({ id: o.id, entity: 'order', amount: o.amount, amount_paid: o.status === 'paid' ? o.amount : 0, amount_due: o.status === 'paid' ? 0 : o.amount,
  currency: 'INR', receipt: o.receipt, status: o.status, attempts: o.payments.length, created_at: Math.floor(Date.now() / 1000) });
const entityPay = p => ({ id: p.id, entity: 'payment', amount: p.amount, currency: 'INR', status: p.status, order_id: p.orderId, method: 'card' });

async function fire(o, event, amount, extra) {
  const payId = 'pay_' + rand(14);
  const evId = 'evt_' + rand(14);
  if (event === 'captured' && !(extra && extra.badSignature)) { o.status = 'paid'; o.payments.push({ id: payId, amount: o.amount, status: 'captured', orderId: o.id }); }
  try {
    const r = await sendWebhook({ url: WH_URL, secret: WH_SECRET, event, orderId: o.id, amount: amount ?? o.amount, paymentId: payId, eventId: evId, ...(extra || {}) });
    lastEvent = { url: WH_URL, secret: WH_SECRET, event, orderId: o.id, amount: amount ?? o.amount, paymentId: payId, eventId: evId };
    log(`webhook payment.${event} for ${o.id} (${rupees(amount ?? o.amount)}) -> backend answered ${r.status >= 300 ? c.r(r.status) : c.g(r.status)}`);
  } catch (e) { log(c.r('could not reach the backend at ' + WH_URL + ': ' + e.message)); }
}

function handle(req, res, text) {
  const url = new URL(req.url, 'http://x');
  const path = url.pathname;
  if (!authOk(req)) { log(c.r(`${req.method} ${path}: authentication failed`)); return send(res, 401, { error: { code: 'BAD_REQUEST_ERROR', description: 'Authentication failed' } }); }
  const body = text ? JSON.parse(text) : {};
  if (req.method === 'POST' && path === '/v1/orders') {
    const o = { id: 'order_' + rand(14), amount: Number(body.amount), receipt: body.receipt, status: 'created', payments: [] };
    orders.set(o.id, o);
    log(`order ${c.b(o.id)} created for ${rupees(o.amount)} (receipt ${o.receipt})` + (process.stdin.isTTY && !AUTO ? c.dim('   [p] pay  [f] fail') : ''));
    if (AUTO) setTimeout(() => fire(o, AUTO === 'fail' ? 'failed' : 'captured'), 1000);
    return send(res, 200, entityOrder(o));
  }
  if (req.method === 'GET' && path === '/v1/payments') return send(res, 200, { entity: 'collection', count: 0, items: [] });
  let m;
  if (req.method === 'GET' && (m = path.match(/^\/v1\/orders\/([^/]+)\/payments$/))) {
    const o = orders.get(m[1]);
    return send(res, 200, { entity: 'collection', count: o ? o.payments.length : 0, items: o ? o.payments.map(entityPay) : [] });
  }
  if (req.method === 'POST' && (m = path.match(/^\/v1\/payments\/([^/]+)\/refund$/))) {
    const r = { id: 'rfnd_' + rand(14), entity: 'refund', payment_id: m[1], amount: Number(body.amount), receipt: body.receipt || null, notes: body.notes || {}, status: 'processed' };
    refunds.push(r);
    log(`refund ${c.b(r.id)} of ${rupees(r.amount)} on ${r.payment_id}`);
    return send(res, 200, r);
  }
  if (req.method === 'GET' && (m = path.match(/^\/v1\/payments\/([^/]+)\/refunds$/))) {
    const skip = Number(url.searchParams.get('skip') || 0), count = Number(url.searchParams.get('count') || 10);
    const items = refunds.filter(r => r.payment_id === m[1]).slice(skip, skip + count);
    return send(res, 200, { entity: 'collection', count: items.length, items });
  }
  send(res, 404, { error: { code: 'BAD_REQUEST_ERROR', description: 'The requested URL was not found' } });
}

http.createServer((req, res) => {
  const chunks = [];
  req.on('data', d => chunks.push(d));
  req.on('end', () => { try { handle(req, res, Buffer.concat(chunks).toString('utf8')); } catch (e) { log(c.r('error ' + e.message)); send(res, 500, { error: { description: e.message } }); } });
}).listen(PORT, '127.0.0.1', () => {
  console.log(c.b('\nRazorpay simulator') + `  http://127.0.0.1:${PORT}   key ${KEY_ID} / ${KEY_SECRET}   webhook -> ${WH_URL}  (secret ${WH_SECRET})` + (AUTO ? `   auto ${AUTO}` : ''));
  console.log(c.dim('Backend needs APP_PAYMENT_RAZORPAY_BASE_URL=http://127.0.0.1:' + PORT + ' and the same key id, secret and webhook secret saved in admin config.'));
  if (process.stdin.isTTY && !AUTO) console.log(c.dim('Keys: [p] pay newest unpaid order  [f] fail it  [d] send last webhook again  [w] pay with a WRONG amount  [b] bad signature  [s] list  [q] quit\n'));
});

if (process.stdin.isTTY && !AUTO) {
  require('readline').emitKeypressEvents(process.stdin);
  process.stdin.setRawMode(true);
  const newest = () => [...orders.values()].filter(o => o.status === 'created').pop();
  process.stdin.on('keypress', async (_, key) => {
    if (!key) return;
    if (key.ctrl && key.name === 'c') process.exit(0);
    const o = newest();
    switch (key.name) {
      case 'p': o ? await fire(o, 'captured') : log('no unpaid order'); break;
      case 'f': o ? await fire(o, 'failed') : log('no unpaid order'); break;
      case 'w': o ? await fire(o, 'captured', o.amount - 100) : log('no unpaid order'); break;
      case 'b': o ? await fire(o, 'captured', o.amount, { badSignature: true }) : log('no unpaid order'); break;
      case 'd': if (lastEvent) { const r = await sendWebhook(lastEvent); log(`replayed ${lastEvent.eventId} -> ${r.status}`); } else log('nothing sent yet'); break;
      case 's': [...orders.values()].forEach(x => console.log(`  ${x.id} ${rupees(x.amount)} ${x.status} receipt ${x.receipt}`)); refunds.forEach(r => console.log(`  ${r.id} refund ${rupees(r.amount)} of ${r.payment_id}`)); break;
      case 'q': process.exit(0);
      default: break;
    }
  });
}
