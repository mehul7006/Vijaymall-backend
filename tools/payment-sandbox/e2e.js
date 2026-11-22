#!/usr/bin/env node
/**
 * End-to-end payment check against a RUNNING backend (dev profile: login code 12345). Zero dependencies, Node 18+.
 *
 *   node e2e.js razorpay [options]     online order -> Razorpay order -> signed webhook -> order PLACED
 *   node e2e.js paytm    [options]     card machine: config -> add machine -> test -> start sale -> poll -> APPROVED -> void
 *
 * common:    --api http://localhost:8080   --admin-email admin@vijaysupermall.local
 * razorpay:  --key-id rzp_test_sim  --key-secret simsecret  --webhook-secret whsec_sim  [--refund]
 *            (use your real rzp_test_ key id and secret to create the order at Razorpay itself; the webhook is then signed by this script,
 *             with whatever --webhook-secret you pass, because Razorpay cannot reach your laptop)
 * paytm:     --machine-url http://127.0.0.1:8089  --mid SANDBOXMID  --key 0123456789abcdef  --channel WEB  --terminal SBX00001
 *            --amount 12500  --expect APPROVED|DECLINED|CANCELLED|EXPIRED  --wait 90  [--no-void]
 *            --machine-url is what the BACKEND uses to reach the machine (inside Docker, the sidecar shares the api container's localhost).
 */
'use strict';
const crypto = require('crypto');
const args = process.argv.slice(2);
const flow = args[0];
const opt = (n, d) => { const i = args.indexOf('--' + n); return i >= 0 && args[i + 1] !== undefined ? args[i + 1] : d; };
const API = opt('api', 'http://localhost:8080').replace(/\/$/, '');
const ADMIN = opt('admin-email', 'admin@vijaysupermall.local');
const G = s => `\x1b[32m${s}\x1b[0m`, R = s => `\x1b[31m${s}\x1b[0m`, D = s => `\x1b[2m${s}\x1b[0m`;
let failed = 0;
const step = (ok, text, more) => { if (!ok) failed++; console.log(`${ok ? G('PASS') : R('FAIL')}  ${text}${more ? D('  ' + more) : ''}`); return ok; };
const info = s => console.log(D('      ' + s));
const sleep = ms => new Promise(r => setTimeout(r, ms));
const die = m => { console.error(R('\n' + m)); process.exit(1); };

async function call(method, path, token, body, headers) {
  let res;
  try {
    res = await fetch(API + path, { method, headers: { ...(body ? { 'Content-Type': 'application/json' } : {}), ...(token ? { Authorization: 'Bearer ' + token } : {}), ...(headers || {}) }, body: body ? JSON.stringify(body) : undefined });
  } catch (e) { die(`Cannot reach the backend at ${API} (${e.message}). Is it running? Try: curl ${API}/actuator/health  (port 9090 in Docker)`); }
  const text = await res.text();
  let json = null; try { json = JSON.parse(text); } catch { /* not json */ }
  return { status: res.status, json, text };
}

async function login(email) {
  const sent = await call('POST', '/api/v1/auth/otp/send', null, { email });
  if (sent.status >= 300) die(`otp/send failed ${sent.status} ${sent.text}`);
  const v = await call('POST', '/api/v1/auth/otp/verify', null, { email, otp: '12345', deviceId: crypto.randomUUID() });
  if (v.status >= 300 || !v.json?.accessToken) die(`login failed ${v.status} ${v.text}\nThe server must run with the dev profile (fixed login code 12345).`);
  return v.json.accessToken;
}

const save = (token, changes) => call('PUT', '/api/v1/admin/config', token, { changes: Object.entries(changes).map(([key, value]) => ({ key, value: String(value) })) });

// ============================== Razorpay ==============================
async function razorpay() {
  const keyId = opt('key-id', 'rzp_test_sim'), keySecret = opt('key-secret', 'simsecret'), whSecret = opt('webhook-secret', 'whsec_sim');
  const admin = await login(ADMIN);
  step(true, 'signed in as admin');

  let r = await save(admin, { 'razorpay.keyId': keyId, 'razorpay.keySecret': keySecret, 'razorpay.webhookSecret': whSecret });
  step(r.status === 200, 'saved Razorpay keys in admin config', r.status === 200 ? '' : `${r.status} ${r.text}`);

  r = await call('POST', '/api/v1/admin/config/test/razorpay', admin);
  step(r.json?.ok === true, '"Test Razorpay" button', r.json?.message || r.text);
  if (!r.json?.ok) info('If you use the simulator the backend must be started with APP_PAYMENT_RAZORPAY_BASE_URL pointing at it (deploy/docker-compose.sandbox.yml).');

  r = await call('GET', '/api/v1/admin/payment-methods', admin);
  const methods = (r.json?._array || r.json || []).map(m => ({ code: m.code, enabled: m.code === 'ONLINE' ? true : m.enabled }));
  r = await call('PUT', '/api/v1/admin/payment-methods', admin, methods);
  step(r.status === 200, 'switched the ONLINE payment method on', r.status === 200 ? '' : `${r.status} ${r.text}`);

  const email = `buyer-${crypto.randomBytes(4).toString('hex')}@example.com`;
  const buyer = await login(email);
  r = await call('GET', '/api/v1/products?size=20', buyer);
  const product = r.json?.items?.[0];
  if (!product) die('no product in the catalogue (the dev profile loads samples on an empty database)');
  const items = [{ productId: product.id, qty: 1 }];
  const common = { items, coinMode: 'NONE', fulfilment: 'PICKUP' };
  r = await call('POST', '/api/v1/cart/quote', buyer, common);
  const total = r.json?.totalPaise;
  step(Number.isInteger(total), `quoted "${product.nameEn}"`, `total ${total} paise`);

  r = await call('POST', '/api/v1/orders', buyer, { ...common, paymentMethod: 'ONLINE', expectedTotalPaise: total }, { 'Idempotency-Key': crypto.randomUUID() });
  const order = r.json;
  const rzpOrder = order?.paymentSession?.payload?.razorpayOrderId;
  step(r.status === 201 && order.status === 'PAYMENT_PENDING' && !!rzpOrder, 'placed an ONLINE order -> PAYMENT_PENDING with a Razorpay order', rzpOrder || `${r.status} ${r.text}`);
  if (!rzpOrder) return;
  info(`key for the checkout page: ${order.paymentSession.payload.keyId}   amount ${order.paymentSession.payload.amountPaise}`);

  const hook = async (event, amount, { secret = whSecret, eventId = 'evt_' + crypto.randomBytes(7).toString('hex'), payId = 'pay_' + crypto.randomBytes(7).toString('hex') } = {}) => {
    const entity = { id: payId, entity: 'payment', amount, currency: 'INR', order_id: rzpOrder, status: event === 'captured' ? 'captured' : 'failed', ...(event === 'failed' ? { error_description: 'declined (test)' } : {}) };
    const body = JSON.stringify({ entity: 'event', event: 'payment.' + event, payload: { payment: { entity } } });
    const sig = crypto.createHmac('sha256', secret).update(body, 'utf8').digest('hex');
    // the raw string must be sent as is: the signature covers these exact bytes
    const raw = await fetch(API + '/api/v1/payments/webhook/razorpay', { method: 'POST', headers: { 'Content-Type': 'application/json', 'x-razorpay-signature': sig, 'x-razorpay-event-id': eventId }, body });
    return { status: raw.status, eventId, payId };
  };
  const getOrder = async () => (await call('GET', '/api/v1/orders/' + order.id, buyer)).json;

  let w = await hook('captured', total, { secret: whSecret + 'WRONG' });
  step(w.status >= 400 && w.status < 500, 'webhook with a WRONG signature is refused', `HTTP ${w.status}`);
  step((await getOrder()).status === 'PAYMENT_PENDING', 'order is still PAYMENT_PENDING after the forged webhook');

  w = await hook('failed', 0);
  step(w.status === 200, 'payment.failed webhook accepted', `HTTP ${w.status}`);
  step((await getOrder()).status === 'PAYMENT_PENDING', 'a failed attempt keeps the order open for a retry');

  w = await hook('captured', total);
  step(w.status === 200, 'payment.captured webhook accepted', `HTTP ${w.status}`);
  let o = await getOrder();
  step(o.status === 'PLACED' && o.paymentStatus === 'CAPTURED', 'order is PLACED and paymentStatus CAPTURED', `${o.status} / ${o.paymentStatus}`);

  const again = await hook('captured', total, { eventId: w.eventId, payId: w.payId });
  step(again.status === 200 && (await getOrder()).status === 'PLACED', 'the same event delivered twice is harmless', `HTTP ${again.status}`);

  if (args.includes('--refund')) {
    let s = await call('POST', `/api/v1/admin/orders/${order.id}/status`, admin, { status: 'CONFIRMED' });
    step(s.status === 200, 'admin confirmed the order', `${s.status}`);
    s = await call('POST', `/api/v1/admin/orders/${order.id}/reject`, admin, { reason: 'sandbox refund test' });
    step(s.json?.paymentStatus === 'REFUNDED', 'admin rejected a paid order -> refund sent to Razorpay', `${s.json?.status} / ${s.json?.paymentStatus} ${s.status === 200 ? '' : s.text}`);
    info('With the simulator the refund shows in its window. With real Razorpay a made-up payment id cannot be refunded: use the simulator for this step.');
  }
}

// ============================== Paytm ==============================
async function paytm() {
  const base = opt('machine-url', 'http://127.0.0.1:8089'), mid = opt('mid', 'SANDBOXMID'), key = opt('key', '0123456789abcdef');
  const channel = opt('channel', 'WEB'), terminalId = opt('terminal', 'SBX00001'), amount = Number(opt('amount', '12500'));
  const expect = opt('expect', 'APPROVED'), waitSec = Number(opt('wait', '90'));
  const admin = await login(ADMIN);
  step(true, 'signed in as admin');

  let r = await save(admin, { 'paytm.baseUrl': base, 'paytm.environment': 'STAGING', 'paytm.mid': mid, 'paytm.merchantKey': key, 'paytm.channelId': channel, 'paytm.pollSeconds': 3, 'paytm.waitSeconds': 30 });
  step(r.status === 200, 'saved Paytm settings (sandbox address, mid, key, channel)', r.status === 200 ? '' : `${r.status} ${r.text}`);
  r = await save(admin, { 'paytm.enabled': 'true' });
  step(r.status === 200, 'switched the Paytm card machine on', r.status === 200 ? '' : `${r.status} ${r.text}`);

  r = await call('POST', '/api/v1/admin/payment-terminals', admin, { terminalId, name: 'Sandbox counter' });
  let machine = r.json;
  if (r.status === 409) {
    const list = await call('GET', '/api/v1/admin/payment-terminals?size=100', admin);
    machine = (list.json?.items || []).find(t => t.terminalId === terminalId);
    step(!!machine, `machine ${terminalId} already existed, reusing it`);
  } else step(r.status === 201, `added card machine ${terminalId}`, r.status === 201 ? '' : `${r.status} ${r.text}`);
  if (!machine?.id) return;
  if (machine.active === false) await call('PUT', '/api/v1/admin/payment-terminals/' + machine.id, admin, { name: machine.name, active: true });

  r = await call('POST', `/api/v1/admin/payment-terminals/${machine.id}/test`, admin);
  step(r.json?.ok === true, '"Test" button: signature accepted by the machine', `${r.json?.code} ${r.json?.message || ''}`);
  if (r.json?.code === 'BAD_CREDENTIALS') info('The simulator and the backend disagree on merchant key / mid / channel: compare --key --mid --channel.');
  if (r.json?.code === 'NETWORK') info('The backend cannot reach ' + base + '. In Docker run the machine with the sandbox compose file (it shares the api container network).');

  r = await call('GET', '/api/v1/pos/payment-channels', admin);
  const channels = r.json?._array || r.json || [];
  const ch = channels.find(c => c.provider === 'paytm' && c.terminalId === terminalId);
  step(!!ch, 'the till lists the machine as a CARD channel', ch ? `moneyAccountId ${ch.moneyAccountId}` : JSON.stringify(channels).slice(0, 200));
  if (!ch) return;

  const reference = 'SBX-' + Date.now();
  r = await call('POST', '/api/v1/pos/terminal/payments', admin, { amountPaise: amount, reference, moneyAccountId: ch.moneyAccountId });
  let s = r.json;
  step(r.status === 201 && !!s?.id, `started a card payment of ${amount} paise`, `${s?.state}/${s?.providerStatus} ${r.status === 201 ? '' : r.text}`);
  if (!s?.id) return;
  console.log(D(`      >>> now look at the machine window: ${expect === 'APPROVED' ? 'press c (card) or u (UPI)' : 'press d (decline) or x (cancel)'} unless it runs in automatic mode`));

  const replay = await call('POST', '/api/v1/pos/terminal/payments', admin, { amountPaise: amount, reference, moneyAccountId: ch.moneyAccountId });
  step(replay.json?.id === s.id, 'starting again with the same reference returns the SAME payment (no double charge)');

  const until = Date.now() + waitSec * 1000;
  while (s.open && Date.now() < until) {
    await sleep(Math.max(1, s.pollAfterSeconds || 3) * 1000);
    s = (await call('GET', '/api/v1/pos/terminal/payments/' + s.id, admin)).json;
    process.stdout.write(D(`      polling: ${s.state}/${s.providerStatus}\r`));
  }
  console.log('');
  const want = { APPROVED: 'APPROVED', DECLINED: 'DECLINED', CANCELLED: 'CANCELLED', EXPIRED: 'EXPIRED' }[expect] || expect;
  step(s.state === want, `payment ended ${want}`, `${s.state}/${s.providerStatus} ${s.message || ''}`);
  if (s.state === 'APPROVED') {
    step(!!s.rrn && !!s.approvalCode, 'card details stored for the bill', `${s.payMethod} ${s.cardScheme || ''} ${s.maskedCard || ''} RRN ${s.rrn} auth ${s.approvalCode}`);
    if (!args.includes('--no-void')) {
      const v = await call('POST', `/api/v1/pos/terminal/payments/${s.id}/void`, admin);
      step(v.status === 200 && v.json?.state === 'CANCELLED', 'same-day void of the paid payment', `${v.status} ${v.json?.state || v.text}`);
    }
  }
}

(async () => {
  if (flow === 'razorpay') await razorpay();
  else if (flow === 'paytm') await paytm();
  else { console.log('usage: node e2e.js razorpay|paytm [options]   (see the header of this file)'); process.exit(2); }
  console.log(failed ? R(`\n${failed} step(s) FAILED`) : G('\nall steps passed'));
  process.exit(failed ? 1 : 0);
})().catch(e => die(e.stack || String(e)));
