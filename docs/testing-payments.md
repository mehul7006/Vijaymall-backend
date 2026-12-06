# Testing Razorpay and Paytm from the terminal

What is where:

| Piece | Where | State |
|---|---|---|
| Razorpay online payments (orders, webhook, refunds, "Test Razorpay" button, settlements) | `payment/infra/Razorpay*.java` | built, unit and integration tested against fakes |
| Paytm card machine (sale, status, void, machines master, settlements) | `payment/paytm/**` | built, tested against an in-JVM fake only. **Never run against real Paytm** (see `frontend/73-paytm-terminal.md`, "Before go-live") |
| Terminal simulators and the end-to-end runner (this guide) | `tools/payment-sandbox/` | simulators tested on their own; the runner is written against the API as documented |
| Docker overlay that puts the simulators next to the API | `deploy/docker-compose.sandbox.yml` | config validated |

Nothing here moves real money. Needs: Docker, Node 18+ (for `e2e.js` and the simulators; the simulators also run in Docker, so Node on the host is only needed for `e2e.js`).

## Level 0: the automated tests (no setup beyond JDK 27 + Maven)

```bash
mvn -q test -Dtest='Razorpay*Test,Paytm*Test,TerminalServiceDispatchTest,RefundNotSentTwiceTest'   # unit tests, seconds
mvn -q verify -Dit.test='OnlinePaymentIT,PaytmTerminalIT,UnifiedCardMachineIT,SettlementIT'        # integration tests, need Docker (Testcontainers)
```

These already prove the logic. Levels 1 to 3 let you watch it work by hand and are what you do before going near real credentials.

## Level 1: everything local, no accounts

### 1. Start the dev stack with the sandbox overlay

```bash
cd deploy
MODE=dev ./generate-prod-env.sh                     # only if deploy/dev.env does not exist; keep OTP_FIXED_CODE=12345
(cd .. && mvn -q package -DskipTests)               # builds target/mall-api-0.1.0-SNAPSHOT.jar
docker compose -f docker-compose.prod.yml -f docker-compose.sandbox.yml --env-file dev.env up -d --build
curl http://localhost:9090/actuator/health          # {"status":"UP"} after about a minute
```

Dev profile: login code is always `12345`, seeded admin is `admin@vijaysupermall.local`, sample products are loaded. Never do this on a server customers use.

### 2. Paytm card machine

**Terminal 1: the machine.** It is a small terminal app that plays the Paytm wireless machine. It checks the request signature with the merchant key, so a wrong key gives `0330` exactly as Paytm would.

```bash
cd deploy
docker compose -f docker-compose.prod.yml -f docker-compose.sandbox.yml --env-file dev.env run --rm paytm-machine
```

No Docker? On the host with the backend running natively: `cd tools/payment-sandbox && node paytm-machine.js --mid SANDBOXMID --channel WEB`.

Keys in the machine window: `c` pay by card, `u` pay by UPI, `d` decline, `x` cancel on the machine, `i` switch the terminal inactive, `b` refuse the next sale as busy, `l` lose the next answer (the backend must end as UNKNOWN then resolve itself), `e` answer the next sale with HTTP 500, `m` cycle automatic modes, `s` list sales, `q` quit.

**Terminal 2: the whole flow, automated.**

```bash
cd tools/payment-sandbox
node e2e.js paytm            # then press c in terminal 1 when the sale appears
```

It signs in as admin, saves the Paytm settings (`paytm.baseUrl=http://127.0.0.1:8089`, MID, 16-character key, channel), switches Paytm on, adds machine `SBX00001`, presses the Test button, checks the till lists it, starts a 125.00 payment, checks a repeat with the same reference returns the same payment, polls to the end, checks RRN and approval code are stored, and voids it. Each step prints `PASS` or `FAIL`.

Other outcomes: `node e2e.js paytm --expect DECLINED` (press `d`), `--expect CANCELLED` (press `x`), `--expect EXPIRED` (press nothing; it ends after `paytm.waitSeconds`, 30 here; use `--wait 60`). For a hands-off run start the machine with `--mode card` (append `--mode card` to the docker command, or run `node paytm-machine.js --mode card`).

**By hand with curl** (what `e2e.js` does, so you can see the API):

```bash
API=http://localhost:8080
login() { curl -s $API/api/v1/auth/otp/send -H 'Content-Type: application/json' -d "{\"email\":\"$1\"}" >/dev/null
          curl -s $API/api/v1/auth/otp/verify -H 'Content-Type: application/json' -d "{\"email\":\"$1\",\"otp\":\"12345\",\"deviceId\":\"cli\"}"; }
login admin@vijaysupermall.local          # copy "accessToken" into:  T=eyJ...

# settings (save the pieces first, switch on last)
curl -X PUT $API/api/v1/admin/config -H "Authorization: Bearer $T" -H 'Content-Type: application/json' -d '{"changes":[
 {"key":"paytm.baseUrl","value":"http://127.0.0.1:8089"},{"key":"paytm.mid","value":"SANDBOXMID"},
 {"key":"paytm.merchantKey","value":"0123456789abcdef"},{"key":"paytm.channelId","value":"WEB"}]}'
curl -X PUT $API/api/v1/admin/config -H "Authorization: Bearer $T" -H 'Content-Type: application/json' -d '{"changes":[{"key":"paytm.enabled","value":"true"}]}'

curl -X POST $API/api/v1/admin/payment-terminals -H "Authorization: Bearer $T" -H 'Content-Type: application/json' -d '{"terminalId":"SBX00001","name":"Counter 1"}'   # note "id"
curl -X POST $API/api/v1/admin/payment-terminals/<id>/test -H "Authorization: Bearer $T"          # {"ok":true,"code":"OK",...}
curl $API/api/v1/pos/payment-channels -H "Authorization: Bearer $T"                               # note moneyAccountId of the paytm channel
curl -X POST $API/api/v1/pos/terminal/payments -H "Authorization: Bearer $T" -H 'Content-Type: application/json' -d '{"amountPaise":12500,"reference":"BILL-1","moneyAccountId":"<moneyAccountId>"}'   # note "id"
# press c in the machine window, then:
curl $API/api/v1/pos/terminal/payments/<id> -H "Authorization: Bearer $T"                         # "state":"APPROVED", rrn, approvalCode
curl -X POST $API/api/v1/pos/terminal/payments/<id>/void -H "Authorization: Bearer $T"            # same-day void
```

On Windows PowerShell use `curl.exe` (not the `curl` alias) and put JSON in single quotes with the inner quotes doubled, or just use Git Bash or `e2e.js`.

**What to check and how to read the result**

| You do | Expect |
|---|---|
| Press `c` | `APPROVED`, `providerStatus` SUCCESS, `payMethod` CREDIT_CARD, masked card `411111XXXXXX1111`, RRN 12 digits |
| Press `u` | `APPROVED`, `payMethod` UPI, masked VPA |
| Press `d` / `x` | `DECLINED` / `CANCELLED` |
| Press `i`, then start a sale | 422 `TERMINAL_REJECTED`, `details.reason` `TERMINAL_INACTIVE` |
| Press `b`, then start a sale | 422 `TERMINAL_REJECTED`, reason `TERMINAL_BUSY_AT_PAYTM` |
| Press `l`, then start a sale | 201 with `providerStatus` UNKNOWN, then the server's own status check resolves it; **only one sale request reaches the machine** (watch the window) |
| Press `e`, then start a sale | `FAILED`/`DECLINED` or UNKNOWN then resolved, never a second charge |
| Start the machine with `--key 0000000000000000` | admin Test button: `BAD_CREDENTIALS`; a sale: 422 `TERMINAL_REJECTED` reason `BAD_CHECKSUM` |
| Kill the machine, press Test | `NETWORK` |
| Start two sales on one machine | second is 409 `TERMINAL_BUSY` with `details.openPaymentId` |
| Restart the API container mid-sale, then press `c` | the payment still reaches APPROVED (it survives restarts) |
| Cancel from the till while pending | 409 `CANCEL_ON_MACHINE` until you press `x` (Paytm has no cancel API; this is by design) |

To put the payment on a bill: `POST /api/v1/pos/sales` with a payment line `{"mode":"CARD","amountPaise":12500,"terminalPaymentId":"<id>"}` (full rules in `frontend/73-paytm-terminal.md`, section 3). Then `GET /api/v1/admin/receipts?provider=paytm` shows it.

### 2b. Paytm settlements (the bank-side "hook")

Paytm machine payments have no webhook; the settlement report is the second inbound path. A machine payment is matched to its bill line by **Order ID** (our payment id without dashes) and amount.

1. Take a machine payment **and put it on a bill** (sale line with `terminalPaymentId`), then pay it in the simulator (`u` or `c`).
2. `cd tools/payment-sandbox && node make-settlement-csv.js` writes `settlement.csv` from the simulator's paid sales (Paytm "Settlement Report" columns, a fee of 1.5% plus 18% GST, one UTR). Add `--import` to import it too and print the receipts and open exceptions (`--admin-email` if your admin is not `devadmin@mall.com`).
3. By hand: app > More > Bank and settlements > Settlements > Import statement (account = the Paytm machine) or `POST /api/v1/admin/settlements/import?moneyAccountId=<id>&format=PAYTM` with the file.
4. Expect: Settlements lists one settlement with the UTR; Receipts shows the line with `utr`, fee, tax and net; Unsettled no longer lists it. Import the same file again: "Already imported", nothing counted twice.

Negative cases (re-run the generator with a flag, then import): `--wrong-amount` gives an `AMOUNT_MISMATCH` exception with our amount as `expectedPaise`; `--unknown` gives an `UNMATCHED_ITEM` exception; `--failed` adds a FAILURE row that must be skipped.

### 2c. Paytm notifications (the webhook receiver)

Restart the backend first (a new table is created on start). Start the machine with `node paytm-machine.js --mid SANDBOXMID --channel WEB --notify-url http://localhost:8080/api/v1/payments/webhook/paytm`. When you press `u`, `c`, `d` or `x`, the machine also pushes a signed payment-status notification, and its window logs what the backend answered (`200 {"status":"ok","kind":"PAYMENT_STATUS","applied":"RECHECKED"...}`).

Expect: the backend asks the machine for the real status (you see a status call in the machine's log; the notification itself is never trusted); a second identical delivery answers `duplicate:true`; `GET /api/v1/admin/payments/paytm-notifications` lists every notification with `verified`, `applied` and the linked payment (`?verified=false` shows refused ones). A refund notification only confirms a refund that already exists in our queue (see `frontend/73-paytm-terminal.md`, section 4b). The notification signing rule is the part not yet confirmed with Paytm: if real notifications show up as `verified=false`, that rule needs changing.

### 3. Razorpay with the simulator

**Terminal 1: the fake Razorpay** (also plays the customer and sends signed webhooks to the API):

```bash
cd deploy
docker compose -f docker-compose.prod.yml -f docker-compose.sandbox.yml --env-file dev.env run --rm razorpay-sim
# no Docker: APP_PAYMENT_RAZORPAY_BASE_URL=http://127.0.0.1:8090 on the backend, then: node razorpay-sim.js serve
```

The overlay already points the API at it (`APP_PAYMENT_RAZORPAY_BASE_URL`); the API reads that at start-up, so it is picked up by the `up -d` in step 1.

**Terminal 2:**

```bash
cd tools/payment-sandbox
node e2e.js razorpay
```

Steps it runs, each `PASS`/`FAIL`: save the keys (`rzp_test_sim`, `simsecret`, webhook secret `whsec_sim`); the **Test Razorpay button** (`POST /admin/config/test/razorpay`); switch the `ONLINE` method on; a new customer places an online order, which becomes `PAYMENT_PENDING` with a Razorpay order id; a webhook with a **wrong signature is refused** and the order stays pending; `payment.failed` keeps the order open for a retry; `payment.captured` turns it `PLACED` / `CAPTURED`; the **same event delivered twice is harmless**. Add `--refund` to also have the admin reject the paid order and watch the refund arrive in terminal 1.

`e2e.js` signs the webhooks itself, so it needs only the simulator's API. For the interactive version, place an order from the app, curl or Swagger (`/swagger-ui`), then in terminal 1 press `p` to pay it. Other keys: `f` fail, `w` captured with a **wrong amount** (the order must not be placed and the odd payment is refunded), `b` bad signature, `d` redeliver the last event, `s` list.

**Curl for a single webhook** (any time, with or without the simulator running):

```bash
node tools/payment-sandbox/razorpay-sim.js webhook --url http://localhost:8080/api/v1/payments/webhook/razorpay \
  --secret whsec_sim --event captured --order order_XXXX --amount 12300            # add --bad-signature to see the refusal
```

## Level 2: real Razorpay test mode (free, no money, real Razorpay servers)

1. Razorpay dashboard, switch to **Test Mode**, Settings > API Keys > Generate Test Key. You get a `rzp_test_...` id and a secret.
2. Use the plain dev stack (no overlay, so the API talks to the real `api.razorpay.com`): `docker compose -f docker-compose.prod.yml --env-file dev.env up -d --build`. If you used the overlay, `up -d` again without the second `-f` recreates the api container.
3. `cd tools/payment-sandbox && node e2e.js razorpay --key-id rzp_test_XXXX --key-secret <secret> --webhook-secret mysecret123`. The order is created **at Razorpay**; the Test button proves the keys; the webhook is signed by the script with the secret it just saved (Razorpay cannot reach your laptop). Check the order in the dashboard under Transactions > Orders.
4. To really pay a Razorpay order: take `keyId`, `razorpayOrderId`, `amountPaise` from the `paymentSession.payload` of the order response, open `tools/payment-sandbox/razorpay-checkout.html` in a browser, pay with test card `4111 1111 1111 1111` (any future expiry, any CVV, OTP `1234`) or test UPI `success@razorpay`. The page prints the exact `razorpay-sim.js webhook ...` command (with the real payment id) to run next; the order then goes `PLACED`.
5. To receive Razorpay's own webhook instead of firing it: expose the API with a tunnel (`cloudflared tunnel --url http://localhost:8080` or `ngrok http 8080`), add `https://<tunnel>/api/v1/payments/webhook/razorpay` in Dashboard > Settings > Webhooks with events `payment.captured` and `payment.failed` and a secret, and save the same secret as `razorpay.webhookSecret` in admin config.
6. Refunds: admin confirms then rejects a paid order (`--refund` does this with the simulator; with real Razorpay do it from the admin screen after step 4 with the real payment id) and check Dashboard > Transactions > Refunds.

## Level 3: real Paytm

Only after Levels 1 and 2. You need from Paytm: a staging MID, the 16-character merchant key, the **channel id**, a staging terminal id, wireless/cloud ECR enabled on the MID, and the staging host. A physical Paytm wireless machine (or Paytm's own test device) is required; there is no software-only Paytm machine.

1. Admin config > Paytm group: set `paytm.environment=STAGING`, `paytm.mid`, `paytm.merchantKey`, `paytm.channelId`; set `paytm.baseUrl` to the host Paytm gave you (the built-in default host is a guess). Switch `paytm.enabled` on.
2. Machines: add the real terminal id and press **Test**. `OK` means Paytm accepted our signature. `BAD_CREDENTIALS` means the signature or MID/channel differ: this is the first real-world proof of the checksum, so run it before anything else.
3. Take a small card payment (Rs 1.00) the same way as Level 1. Void it the same day.
4. Walk through "Before go-live" in `frontend/73-paytm-terminal.md` (12 numbered items) and tick each one against what Paytm's staging actually returned. Anything that differs from the simulator is a finding to fix in `PaytmEdcClient` / `PaytmResultCode`, and the simulator should then be changed to match.

## When something fails

| Symptom | Cause |
|---|---|
| `e2e.js`: "Cannot reach the backend" | API not up yet (health on port 9090), or wrong `--api` |
| login fails | not the dev profile; the code `12345` only exists there |
| Test Razorpay: "Could not reach Razorpay" | overlay not used (API goes to the real host) or the simulator is not running |
| Test Razorpay: "refused the keys" | key id/secret differ between simulator (`--key-id`, `--key-secret`) and admin config |
| saving `paytm.baseUrl` is 400 "must start with https://" | only `http://localhost...` and `http://127.0.0.1...` may be plain http; do not use `host.docker.internal`. Use the overlay (it shares the api network) |
| Paytm Test: `NETWORK` | the backend cannot reach `paytm.baseUrl`: with Docker the machine must be started through the overlay's `paytm-machine` service |
| Paytm Test: `BAD_CREDENTIALS` | `--key`, `--mid`, `--channel` of the machine differ from admin config |
| sale stuck on UNKNOWN / PENDING | the machine window has the sale: press a key; the backend polls every `paytm.pollSeconds` (3 in `e2e.js`) |
| webhook returns 4xx | wrong secret (admin `razorpay.webhookSecret` vs the one used to sign) |
| order stays `PAYMENT_PENDING` after a captured webhook | the amount differs from the order total (by design: the odd payment is refunded) or the order id in the webhook is not the one the backend created |
| refund step fails with real Razorpay | the payment id is invented; refund only works on a payment that exists at Razorpay |
