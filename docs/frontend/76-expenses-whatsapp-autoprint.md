# 76. Expenses, WhatsApp bills, auto-print slip, collapsible Configuration

Four things for the Flutter team. Everything below is live on the server; nothing needs a hard-coded setting key except the three switches named here.

## 1. Auto print the payment slip

- New setting `print.autoPaymentSlip` (group "Counter rules", default `true`). The admin changes it in Configuration like any other setting.
- `GET /api/v1/pos/shop` now also returns `autoPrintPaymentSlip` (boolean). Read it with the shop data and cache it with the rest (needed offline).
- It also returns `shortcuts`: JSON text of the shortcut keys the admin changed (`{"pos.cash":"F1","pos.hold":"Ctrl+H"}`, `""` = no key, blank = none changed). The built-in keys live in the app (`lib/data/shortcuts.dart`). Saved with `PUT /admin/config` as `pos.shortcuts`; unknown keys and one key for two actions are refused with 400.
- Till rule: when it is `true`, as soon as a payment succeeds (counter sale `201`, a card machine / Paytm payment `APPROVED` that completes the bill) call `GET /pos/sales/{id}/receipt?width=32|48` and send the text to the printer without a button press. When `false`, show the Print button as before. Keep a manual Print / Reprint button either way.
- Printing is done by the app; the server only supplies the switch and the text.

## 2. Expenses (admin menu: next to Purchases and Money)

Add an **Expenses** entry beside Purchases and the money screens. It lists expenses and has an **Add expense** form. All calls are admin only.

| Call | Use |
|---|---|
| `GET /api/v1/admin/expense-heads?activeOnly=true` | Head picker (array of `{id, name, active}`). Seeded: Rent, Electricity, Salary, Transport, Repairs, Tea and refreshments, Other. `activeOnly=false` (default) for the manage screen. |
| `POST /api/v1/admin/expense-heads` `{name}` | "Add head" (for example Packing material). `409 DUPLICATE_HEAD_NAME` if it exists. |
| `PUT /api/v1/admin/expense-heads/{id}` `{name?, active?}` | Rename or switch off. A switched-off head is no longer offered; old expenses keep it. |
| `GET /api/v1/admin/money-accounts?active=true` | "Paid from" picker. Offer every active account: `CASH`, `BANK`, `UPI`, `CARD_TERMINAL`, `GATEWAY`. |
| `POST /api/v1/admin/expenses` | Save an expense. Send an `Idempotency-Key` so a double tap pays once. |
| `GET /api/v1/admin/expenses?headId&moneyAccountId&from&to&includeCancelled&page&size` | List, newest first. Also returns `totalPaise` and `byHead[]` for the same filter (use for the summary strip). `from`/`to` are days, both included. |
| `GET /api/v1/admin/expenses/{id}` | One expense. |
| `POST /api/v1/admin/expenses/{id}/cancel` `{reason}` | Cancel a wrong entry. The money goes back. Reason is required. |

**Add body:** `{ "headId": "...", "amountPaise": 250000, "moneyAccountId": "...", "paidAt": "2026-11-21T10:00:00Z" (optional, default now), "paidTo": "Landlord" (optional, 100), "reference": "" (100), "note": "" (200) }`

**Balance rule (automatic, server side):** the amount leaves the chosen account at once. A CASH account is the cash in hand, a BANK account that bank's balance, a UPI, card machine or gateway account the money held there. All show it in `GET /admin/money-accounts/{id}/book` as a line with `sourceType` `EXPENSE` (OUT), and a cancel as `EXPENSE_VOID` (IN). The app does not compute balances: after saving, refetch the account or book.

Errors (`400`, `details.fields` names the field): `headId` unknown or switched off, `amountPaise` not 1 to 10 crore rupees, `moneyAccountId` switched off, `paidAt` more than a day ahead, text too long.

## 3. WhatsApp bills (admin can switch on and off)

**Admin switch.** Configuration has a new group **WhatsApp bills**. The key `whatsapp.billsEnabled` (default `false`) is the on/off switch. The other items hold the Meta WhatsApp Cloud API details: `whatsapp.phoneNumberId`, `whatsapp.accessToken` (secret), `whatsapp.template`, `whatsapp.language`, `whatsapp.publicBaseUrl` (the https address customers can open) and an optional `whatsapp.apiBaseUrl`.

The template must be an approved UTILITY template with four body values in this order: `{{1}}` shop name, `{{2}}` bill number, `{{3}}` amount (for example `Rs 250.00`), `{{4}}` link to the bill.

**Automatic send.** When the switch is on and a counter bill has a customer mobile (`cart.customerMobile` on the sale, the field the till already has), the server queues the message when the bill is saved and sends it within a few seconds. A temporary failure is retried (1 min, 5 min, 15 min, 1 h; five tries), then shows `FAILED`. A WhatsApp problem never affects the bill. The till only has to let the cashier type the mobile number, as it does today.

**Till screens.**
- `GET /api/v1/pos/shop` returns `whatsappBillsEnabled`. When `false`, hide the WhatsApp controls.
- `GET /api/v1/pos/sales/{id}/whatsapp` returns `{ enabled, status, mobile, attempts, error, sentAt }`. `status` is `NONE` (never queued), `PENDING`, `SENT` or `FAILED`. Show it on the receipt screen ("Sent on WhatsApp to 98xxxxxx10", "Sending...", "Failed: <error>").
- `POST /api/v1/pos/sales/{id}/whatsapp` with body `{ "mobile": "9876543210" (optional), "force": false }` sends or resends. A blank mobile uses the number on the bill. Use it for "Send on WhatsApp" when the customer gave a number after billing, or for "Send again". `409 WHATSAPP_OFF` when the admin has switched it off; `400` field `mobile` for a bad number.

**The link in the message:** `GET /api/v1/public/bills/{token}` returns the bill as plain text, no sign-in. The token is long and random.

## 4. Configuration screen: collapsible groups (UI only)

`GET /api/v1/admin/config` already returns `groups[]`, each `{ group, label, items[] }`. Show **only the group headings** (Online payment, Paytm card machine, WhatsApp bills, ...) as collapsed rows. Tapping a heading expands that group and shows its items; tapping again collapses it. One group open at a time is fine; remembering the open group while the screen lives is enough.

Nothing about saving changes. Keep one state for all edited items across groups and send only the changed items in one `PUT /api/v1/admin/config`, exactly as before, so a value edited in a group that is later collapsed is still saved. Validation errors come back per `key`: when one belongs to a collapsed group, expand that group and show the error there. Show a small "n changed" badge on a collapsed heading that has unsaved edits.

## What to test

1. Switch `print.autoPaymentSlip` on and off: the till prints by itself only when on.
2. Add a cash expense, open the cash account book: a new OUT line, balance down by the amount. Do the same with a bank account. Cancel it: an IN line, balance back.
3. Switch `whatsapp.billsEnabled` on with real WhatsApp details, ring a bill with a mobile number, watch `GET .../whatsapp` go `PENDING` then `SENT`. Switch it off: no message is sent and the till hides the controls.
4. Configuration: edit values in two different groups, collapse both, press Save: both are saved.
