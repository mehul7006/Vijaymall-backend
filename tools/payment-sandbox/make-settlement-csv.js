#!/usr/bin/env node
/**
 * Makes a Paytm "Settlement Report" CSV for the payments the machine simulator has taken, so you can test the settlement import.
 * Zero dependencies, Node 18+.
 *
 *   node make-settlement-csv.js                       writes settlement.csv from the simulator's paid sales
 *   node make-settlement-csv.js --import              ...and imports it into the backend, then prints receipts and exceptions
 *
 * options:  --sim http://127.0.0.1:8089   --out settlement.csv   --fee-pct 1.5 (commission % of the amount; GST is 18% of that)
 *           --wrong-amount     add Rs 1.00 to the amount of every row  -> the import must raise AMOUNT_MISMATCH
 *           --unknown          add one row for a payment we never took   -> the import must raise an UNMATCHED_ITEM exception
 *           --failed           add one FAILED row                        -> it must be skipped, not imported
 * import:   --api http://localhost:8080  --admin-email devadmin@mall.com
 *
 * What the backend matches on: a machine payment's "Order ID" is our payment id without dashes. The simulator keeps that as the sale's
 * merchantTransactionId, which is what goes in the Order ID column here. Take the payment on a bill first (a sale line with the
 * terminalPaymentId), because settlement matches bill lines, not bare machine payments.
 */
'use strict';
const fs = require('fs');
const crypto = require('crypto');
const args = process.argv.slice(2);
const opt = (n, d) => { const i = args.indexOf('--' + n); return i >= 0 && args[i + 1] !== undefined ? args[i + 1] : d; };
const flag = n => args.includes('--' + n);
const SIM = opt('sim', 'http://127.0.0.1:8089').replace(/\/$/, '');
const OUT = opt('out', 'settlement.csv');
const FEE = Number(opt('fee-pct', '1.5')) / 100;
const G = s => `\x1b[32m${s}\x1b[0m`, R = s => `\x1b[31m${s}\x1b[0m`, D = s => `\x1b[2m${s}\x1b[0m`;
const die = m => { console.error(R(m)); process.exit(1); };

const ist = (d = new Date()) => new Date(d.getTime() + 5.5 * 3600 * 1000).toISOString().replace('T', ' ').slice(0, 19);
const rupees = p => (p / 100).toFixed(2);
const csv = v => /[",\n]/.test(String(v)) ? '"' + String(v).replace(/"/g, '""') + '"' : String(v);
const HEADER = ['Transaction ID', 'Order ID', 'Transaction Date', 'Updated date', 'Transaction Type', 'Status', 'Amount', 'Commission', 'GST', 'Settled amount', 'Settled Date', 'UTR no.', 'Split Flag', 'Payment Mode'];

function row({ txnId, orderId, amountPaise, mode, status = 'SUCCESS', utr }) {
  const commission = Math.round(amountPaise * FEE), gst = Math.round(commission * 0.18);
  const now = ist();
  return [txnId, orderId, now, now, 'ACQUIRING', status, rupees(amountPaise), rupees(commission), rupees(gst), rupees(amountPaise - commission - gst), now.slice(0, 10), utr, 'N', mode];
}

async function main() {
  let state;
  try { state = (await (await fetch(SIM + '/_state')).json()).body; }
  catch (e) { die(`Cannot reach the machine simulator at ${SIM} (${e.message}). Start it first: node paytm-machine.js`); }
  const paid = (state.sales || []).filter(s => s.state === 'PAID' && !s.voided);
  if (!paid.length && !flag('unknown')) die('The simulator has no paid, un-voided sale. Take a payment on the till first (press u or c in the simulator).');
  const utr = 'SBXUTR' + crypto.randomBytes(5).toString('hex').toUpperCase();
  const rows = paid.map(s => row({ txnId: 'SBX' + s.rrn, orderId: s.tx, amountPaise: s.amount + (flag('wrong-amount') ? 100 : 0), mode: s.method === 'UPI' ? 'UPI' : 'CC', utr }));
  if (flag('unknown')) rows.push(row({ txnId: 'SBX' + crypto.randomInt(1e11, 1e12), orderId: crypto.randomUUID().replace(/-/g, ''), amountPaise: 9999, mode: 'UPI', utr }));
  if (flag('failed')) rows.push(row({ txnId: 'SBX' + crypto.randomInt(1e11, 1e12), orderId: crypto.randomUUID().replace(/-/g, ''), amountPaise: 5000, mode: 'CC', status: 'FAILURE', utr: '' }));
  fs.writeFileSync(OUT, [HEADER, ...rows].map(r => r.map(csv).join(',')).join('\r\n') + '\r\n');
  console.log(G(`wrote ${OUT}`) + `  ${rows.length} row(s), UTR ${utr}`);
  for (const s of paid) console.log(D(`  order ${s.tx}  terminal ${s.tid}  ${rupees(s.amount)}  ${s.method}  RRN ${s.rrn}`));
  if (!flag('import')) { console.log(D('\nImport it in the app: More > Bank and settlements > Settlements > Import statement, account = the Paytm machine, file = ' + OUT)); return; }
  await importIt(paid);
}

async function importIt(paid) {
  const API = opt('api', 'http://localhost:8080').replace(/\/$/, ''), email = opt('admin-email', 'devadmin@mall.com');
  const j = async (method, path, token, body) => { const r = await fetch(API + path, { method, headers: { ...(token ? { Authorization: 'Bearer ' + token } : {}), ...(body && !(body instanceof FormData) ? { 'Content-Type': 'application/json' } : {}) }, body: body instanceof FormData ? body : body ? JSON.stringify(body) : undefined }); const t = await r.text(); let d = null; try { d = JSON.parse(t); } catch { /* not json */ } return { status: r.status, data: d, text: t }; };
  await j('POST', '/api/v1/auth/otp/send', null, { email });
  const v = await j('POST', '/api/v1/auth/otp/verify', null, { email, otp: '12345', deviceId: 'settlement-test' });
  const token = v.data?.accessToken; if (!token) die('login failed ' + v.status + ' ' + v.text);
  const ch = (await j('GET', '/api/v1/pos/payment-channels', token)).data || [];
  const tid = paid[0]?.tid;
  const machine = ch.find(c => c.provider === 'paytm' && (!tid || c.terminalId === tid)) || ch.find(c => c.provider === 'paytm');
  if (!machine) die('No Paytm machine channel found. Add the machine in the app first (More > Bank and settlements > Paytm machines).');
  console.log(D(`importing into account "${machine.name}" (${machine.terminalId})`));
  const form = new FormData();
  form.append('file', new Blob([fs.readFileSync(OUT)], { type: 'text/csv' }), OUT);
  const imp = await j('POST', `/api/v1/admin/settlements/import?moneyAccountId=${machine.moneyAccountId}&format=PAYTM`, token, form);
  console.log(imp.status < 300 ? G('IMPORT ' + imp.status) : R('IMPORT ' + imp.status), JSON.stringify(imp.data || imp.text).slice(0, 600));
  const ex = (await j('GET', '/api/v1/admin/settlements/exceptions?status=OPEN&size=10', token)).data;
  console.log('\nopen exceptions:', (ex?.items || []).map(e => `${e.kind}${e.expectedPaise != null ? ' expected ' + e.expectedPaise : ''}`).join(', ') || 'none');
  const rc = (await j('GET', '/api/v1/admin/receipts?provider=paytm&size=5', token)).data;
  console.log('\nlatest paytm receipts (utr / fee / tax / net show once settled):');
  for (const r of rc?.items || []) console.log(`  ${r.method}  gross ${r.grossPaise}  fee ${r.feePaise}  tax ${r.taxPaise}  net ${r.netPaise}  utr ${r.utr}  ref ${r.reference}  ${r.status}`);
}
main().catch(e => die(e.stack || String(e)));
