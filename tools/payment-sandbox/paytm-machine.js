#!/usr/bin/env node
/**
 * Paytm wireless card machine (EDC) simulator for the terminal. Zero dependencies, Node 18+.
 *
 * It speaks the same three calls the backend's PaytmEdcClient sends (sale /ecr/payment/request, status /ecr/V2/payment/status,
 * void /ecr/void), verifies the request checksum for real with the merchant key (a wrong key is answered 0330, like Paytm), and
 * lets you play the customer: a sale appears in this window and you press a key to pay by card, pay by UPI, decline or cancel.
 *
 *   node paytm-machine.js                        interactive (you press the keys)
 *   node paytm-machine.js --mode card            automatic: every sale is paid by card after one "pending" answer
 *   node paytm-machine.js --selftest             checks the checksum code and exits
 *
 * Options: --port 8089  --key 0123456789abcdef  --mid SANDBOXMID  --channel WEB  --mode manual|card|upi|decline|cancel|pending
 *          --after 1 (status checks answered "pending" before an automatic result)  --host 127.0.0.1
 *          --notify-url http://localhost:8080/api/v1/payments/webhook/paytm   also push a signed payment-status notification to the backend
 *          when a sale ends (like a Paytm webhook would). The backend must treat it as a hint and re-ask this machine: watch it do that.
 * Leave --mid / --channel out to accept any.
 *
 * Status: this follows the backend's reading of Paytm's public pages. It is NOT Paytm. Passing here proves our request building,
 * signing, polling and bookkeeping; it does not prove Paytm's servers accept the same bytes (see docs/frontend/73-paytm-terminal.md).
 */
'use strict';
const http = require('http');
const crypto = require('crypto');

// ---------- Paytm checksum (same algorithm as PaytmChecksum.java) ----------
const IV = Buffer.from('@@@@&&&&####$$$$', 'utf8');
const SALT_ALPHABET = '9876543210ZYXWVUTSRQPONMLKJIHGFEDCBAabcdefghijklmnopqrstuvwxyz!@#$&_';
const hashWithSalt = (body, salt) => crypto.createHash('sha256').update(body + '|' + salt, 'utf8').digest('hex') + salt;
function encrypt(text, key) {
  const c = crypto.createCipheriv('aes-128-cbc', Buffer.from(key, 'utf8'), IV);
  return Buffer.concat([c.update(text, 'utf8'), c.final()]).toString('base64');
}
function decrypt(b64, key) {
  const d = crypto.createDecipheriv('aes-128-cbc', Buffer.from(key, 'utf8'), IV);
  return Buffer.concat([d.update(Buffer.from(b64, 'base64')), d.final()]).toString('utf8');
}
function generateSignature(body, key) {
  let salt = '';
  for (let i = 0; i < 4; i++) salt += SALT_ALPHABET[crypto.randomInt(SALT_ALPHABET.length)];
  return encrypt(hashWithSalt(body, salt), key);
}
function verifySignature(body, key, checksum) {
  if (!body || !key || !checksum) return false;
  try {
    const plain = decrypt(String(checksum).trim(), key);
    if (plain.length <= 4) return false;
    return plain === hashWithSalt(body, plain.slice(-4));
  } catch { return false; }
}
module.exports = { generateSignature, verifySignature };
if (require.main !== module) return;

// ---------- options ----------
const args = process.argv.slice(2);
const opt = (name, dflt) => { const i = args.indexOf('--' + name); return i >= 0 && args[i + 1] !== undefined ? args[i + 1] : dflt; };
if (args.includes('--selftest')) {
  const k = '0123456789abcdef', b = '{"a":"1"}', s = generateSignature(b, k);
  const ok = verifySignature(b, k, s) && !verifySignature(b + ' ', k, s) && !verifySignature(b, 'fedcba9876543210', s);
  console.log(ok ? 'checksum self-test OK' : 'checksum self-test FAILED');
  process.exit(ok ? 0 : 1);
}
const PORT = Number(opt('port', '8089'));
const HOST = opt('host', '127.0.0.1');
const KEY = opt('key', '0123456789abcdef');
const MID = opt('mid', '');
const CHANNEL = opt('channel', '');
const TTY = Boolean(process.stdin.isTTY);
let MODE = opt('mode', TTY ? 'manual' : 'card');
const AFTER = Number(opt('after', '1'));
const NOTIFY_URL = opt('notify-url', '');

// ---------- machine state ----------
const sales = new Map();          // merchantTransactionId -> sale
let counter = 0;
const inactive = new Set();       // terminal ids that answer 0007
let busyNext = false, loseNext = false, http500Next = false;

const c = { dim: s => `\x1b[2m${s}\x1b[0m`, g: s => `\x1b[32m${s}\x1b[0m`, r: s => `\x1b[31m${s}\x1b[0m`, y: s => `\x1b[33m${s}\x1b[0m`, b: s => `\x1b[1m${s}\x1b[0m` };
const rupees = p => 'Rs ' + (Number(p) / 100).toFixed(2);
const stamp = () => new Date().toTimeString().slice(0, 8);
const log = s => console.log(`${c.dim(stamp())} ${s}`);
const digits = n => Array.from({ length: n }, () => crypto.randomInt(10)).join('');

function pending() { return [...sales.values()].filter(s => s.state === 'PENDING'); }
function banner(s) {
  console.log('\n' + c.y('+--------------- SALE ON MACHINE ' + s.no + ' ---------------'));
  console.log(c.y('| ') + `terminal ${c.b(s.tid)}   amount ${c.b(rupees(s.amount))}   ref ${s.reference}`);
  if (MODE === 'manual') console.log(c.y('| ') + '[c] pay by card  [u] pay by UPI  [d] decline  [x] cancel on machine');
  // The machine's UPI QR: a standard UPI intent link. A real phone scan would pay a real payee, so this one points at a made-up VPA.
  const upi = s.upi;
  console.log(c.y('| ') + 'UPI QR link: ' + upi);
  try { require('qrcode-terminal').generate(upi, { small: true }, q => console.log(q.split('\n').map(l => c.y('| ') + l).join('\n'))); }
  catch { console.log(c.y('| ') + c.dim('(for a QR drawn here: npm install qrcode-terminal in tools/payment-sandbox, host mode only)')); }
  console.log(c.y('+------------------------------------------------\n'));
}

// Same rule as PaytmChecksum.paramsString: values in the order of the sorted keys, joined by '|'.
const paramsSignature = f => generateSignature(Object.keys(f).filter(k => k !== 'CHECKSUMHASH').sort().map(k => f[k] == null ? '' : f[k]).join('|'), KEY);
function notify(s) {
  if (!NOTIFY_URL) return;
  const ok = s.state === 'PAID';
  const f = { ORDERID: s.tx, TXNID: 'SBX' + (s.rrn || digits(12)), STATUS: ok ? 'TXN_SUCCESS' : 'TXN_FAILURE', RESPCODE: ok ? '01' : '227',
    TXNAMOUNT: (s.amount / 100).toFixed(2), PAYMENTMODE: s.method === 'UPI' ? 'UPI' : 'CC' };
  fetch(NOTIFY_URL, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ ...f, CHECKSUMHASH: paramsSignature(f) }) })
    .then(async r => log(`notification for sale ${s.no} -> backend answered ${r.status >= 300 ? c.r(r.status) : c.g(r.status)} ${(await r.text()).slice(0, 160)}`))
    .catch(e => log(c.r(`notification for sale ${s.no} could not be sent: ${e.message}`)));
}

function resolve(s, how) {
  if (s.state !== 'PENDING') return;
  if (how === 'card') { s.state = 'PAID'; s.method = 'CREDIT_CARD'; s.rrn = digits(12); s.auth = crypto.randomBytes(3).toString('hex').toUpperCase(); }
  else if (how === 'upi') { s.state = 'PAID'; s.method = 'UPI'; s.rrn = digits(12); }
  else s.state = 'FAILED';
  log(`sale ${s.no}: ${how === 'card' || how === 'upi' ? c.g('PAID by ' + how.toUpperCase() + ' RRN ' + s.rrn) : c.r(how === 'cancel' ? 'CANCELLED on machine' : 'DECLINED')}`);
  notify(s);
}

// ---------- the three Paytm calls ----------
function reply(res, http_, status, code, msg, extra) {
  const out = JSON.stringify({ head: { version: '3.1' }, body: { resultInfo: { resultStatus: status, resultCode: code, resultMsg: msg }, ...(extra || {}) } });
  res.writeHead(http_, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
  res.end(out);
}
const details = s => s.method === 'UPI'
  ? { payMethod: 'UPI', retrievalReferenceNo: s.rrn, payerVpa: 'customer@okbank', transactionAmount: String(s.amount) }
  : { payMethod: 'CREDIT_CARD', cardScheme: 'VISA', issuerMaskCardNo: '411111XXXXXX1111', retrievalReferenceNo: s.rrn, authCode: s.auth,
      issuingBankName: 'HDFC Bank', acquiringBank: 'Paytm Payments Bank', bankResponseCode: '00', bankResponseMessage: 'Approved', transactionAmount: String(s.amount) };

function handle(req, res, text) {
  const path = req.url.split('?')[0];
  if (req.method === 'OPTIONS') { res.writeHead(204, { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Methods': 'GET,POST,OPTIONS', 'Access-Control-Allow-Headers': 'content-type' }); return res.end(); }
  if (path === '/_state') return reply(res, 200, 'S', '0000', 'state', { mode: MODE, sales: [...sales.values()].slice(-10), inactive: [...inactive] });
  if (path === '/_act') {  // the demo web page plays the customer: {"how":"card|upi|decline|cancel"}
    const how = (JSON.parse(text || '{}').how || '').toLowerCase(), open = pending()[0];
    if (!['card', 'upi', 'decline', 'cancel'].includes(how)) return reply(res, 400, 'F', '0400', 'how must be card, upi, decline or cancel');
    if (!open) return reply(res, 200, 'F', '0404', 'no open sale on the machine');
    resolve(open, how);
    return reply(res, 200, 'S', '0000', 'done', { sale: open });
  }
  let root;
  try { root = JSON.parse(text); } catch { return reply(res, 400, 'F', '0400', 'not json'); }
  const body = root.body || {}, head = root.head || {};
  const rawBody = text.slice(text.indexOf('"body":') + 7, text.length - 1);   // exactly the bytes that were signed
  if (!verifySignature(rawBody, KEY, head.checksum)) { log(c.r(`${path}: BAD CHECKSUM (merchant key differs from --key ${KEY.slice(0, 2)}...)`)); return reply(res, 200, 'F', '0330', 'Checksum mismatch'); }
  if ((MID && body.paytmMid !== MID) || (CHANNEL && head.channelId !== CHANNEL)) {
    log(c.r(`${path}: wrong merchant id / channel id (${body.paytmMid} / ${head.channelId})`)); return reply(res, 200, 'F', '0330', 'Merchant or channel mismatch');
  }
  const tx = body.merchantTransactionId, tid = body.paytmTid;
  if (path === '/ecr/payment/request') return sale(res, body, tx, tid);
  if (path === '/ecr/V2/payment/status') return status(res, tx, tid);
  if (path === '/ecr/void') return voidSale(res, tx);
  return reply(res, 404, 'F', '9999', 'no such path');
}

function sale(res, body, tx, tid) {
  if (inactive.has(tid)) { log(c.r(`sale for ${tid}: machine inactive (0007)`)); return reply(res, 200, 'F', '0007', 'inactive'); }
  if (http500Next) { http500Next = false; log(c.r('sale: answering HTTP 500, sale NOT stored')); res.writeHead(500); return res.end(); }
  if (busyNext || pending().some(s => s.tid === tid)) { busyNext = false; log(c.r(`sale for ${tid}: machine busy (0333)`)); return reply(res, 200, 'F', '0333', 'busy'); }
  if (sales.has(tx)) return reply(res, 200, 'F', '0233', 'duplicate');
  const s = { no: ++counter, tx, tid, amount: Number(body.transactionAmount), reference: body.merchantReferenceNo || '', state: 'PENDING', calls: 0, voided: false };
  s.upi = `upi://pay?pa=sandbox.paytm@paytm&pn=${encodeURIComponent('Vijay Super Mall')}&am=${(s.amount / 100).toFixed(2)}&cu=INR&tn=${encodeURIComponent(s.reference)}&tr=${s.tx}`;
  sales.set(tx, s);
  banner(s);
  if (loseNext) { loseNext = false; log(c.r('sale stored but the ANSWER IS LOST (connection dropped)')); return res.destroy(); }
  reply(res, 200, 'S', '0009', 'accepted');
}

function status(res, tx, tid) {
  if (inactive.has(tid)) return reply(res, 200, 'F', '0007', 'inactive');
  const s = sales.get(tx);
  if (!s) return reply(res, 200, 'F', '0404', 'not found');
  s.calls++;
  if (s.state === 'PENDING' && MODE !== 'manual' && MODE !== 'pending' && s.calls > AFTER) resolve(s, MODE);
  if (s.state === 'PENDING') return reply(res, 200, 'S', s.calls % 2 ? '0010' : '0030', 'pending');
  if (s.state === 'PAID') return reply(res, 200, 'S', '0000', 'ok', details(s));
  return reply(res, 200, 'F', '0011', 'cancelled or failed');
}

function voidSale(res, tx) {
  const s = sales.get(tx);
  if (!s) return reply(res, 200, 'F', '0404', 'not found');
  if (s.voided) return reply(res, 200, 'F', '0182', 'void already requested');
  if (s.state !== 'PAID') return reply(res, 200, 'F', '0011', 'nothing to void');
  s.voided = true;
  log(c.y(`sale ${s.no}: VOIDED`));
  reply(res, 200, 'S', '0009', 'void accepted');
}

http.createServer((req, res) => {
  const chunks = [];
  req.on('data', d => chunks.push(d));
  req.on('end', () => { try { handle(req, res, Buffer.concat(chunks).toString('utf8')); } catch (e) { log(c.r('error ' + e.message)); res.writeHead(500); res.end(); } });
}).listen(PORT, HOST, () => {
  console.log(c.b('\nPaytm machine simulator') + `  http://${HOST}:${PORT}   merchant key ${KEY}   mode ${MODE}` + (MID ? `   mid ${MID}` : '') + (CHANNEL ? `   channel ${CHANNEL}` : ''));
  console.log(c.dim('Put the address above in admin config "paytm.baseUrl" and the same merchant key in "paytm.merchantKey".'));
  if (TTY) console.log(c.dim('Keys: [c] card [u] UPI [d] decline [x] cancel | [i] toggle machine inactive [b] busy next [l] lose next answer [e] HTTP 500 next | [m] cycle mode | [s] list | [q] quit\n'));
  else console.log(c.dim('No terminal attached: mode ' + MODE + ' (use --mode to change).\n'));
});

// ---------- keyboard ----------
if (TTY) {
  require('readline').emitKeypressEvents(process.stdin);
  process.stdin.setRawMode(true);
  const modes = ['manual', 'card', 'upi', 'decline', 'cancel', 'pending'];
  process.stdin.on('keypress', (_, key) => {
    if (!key) return;
    if (key.ctrl && key.name === 'c') process.exit(0);
    const open = pending()[0];
    switch (key.name) {
      case 'c': open ? resolve(open, 'card') : log('no open sale'); break;
      case 'u': open ? resolve(open, 'upi') : log('no open sale'); break;
      case 'd': open ? resolve(open, 'decline') : log('no open sale'); break;
      case 'x': open ? resolve(open, 'cancel') : log('no open sale'); break;
      case 'i': { const t = open ? open.tid : (sales.size ? [...sales.values()].pop().tid : null); if (!t) { log('no terminal seen yet'); break; }
        inactive.has(t) ? inactive.delete(t) : inactive.add(t); log(`terminal ${t} is now ${inactive.has(t) ? c.r('INACTIVE') : c.g('active')}`); break; }
      case 'b': busyNext = true; log('next sale will be refused as BUSY (0333)'); break;
      case 'l': loseNext = true; log('next sale answer will be LOST'); break;
      case 'e': http500Next = true; log('next sale will get HTTP 500 and not be stored'); break;
      case 'm': MODE = modes[(modes.indexOf(MODE) + 1) % modes.length]; log('mode is now ' + c.b(MODE)); break;
      case 's': [...sales.values()].forEach(s => console.log(`  #${s.no} ${s.tid} ${rupees(s.amount)} ${s.state}${s.voided ? ' (voided)' : ''} ${s.reference}`)); break;
      case 'q': process.exit(0);
      default: break;
    }
  });
}
