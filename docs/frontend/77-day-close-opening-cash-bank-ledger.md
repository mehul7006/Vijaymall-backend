# 77. Day close report, opening cash choices, bank and cash ledger

For the Flutter team. All calls are live on the server. Money is always in paise.

## 1. Starting a new day: opening cash

Open-shift screen (`POST /pos/shifts/open`) now asks how the day's cash starts.

1. Call `GET /api/v1/pos/shifts/opening-options` first:

```json
{ "lastClosingPaise": 250000, "lastClosedAt": "2026-11-21T15:30:00Z", "lastClosedBy": "Ravi",
  "suggestedMode": "CARRY_FORWARD", "modes": ["CARRY_FORWARD", "ZERO", "CUSTOM"] }
```
`lastClosingPaise` is `null` when no shift was ever closed (then only ZERO and CUSTOM make sense; `suggestedMode` is `CUSTOM`).

2. Show three choices and a signed adjustment:
   - **Start with last closing (Rs 2,500.00)**: `openingMode: "CARRY_FORWARD"`
   - **Start from zero**: `openingMode: "ZERO"`
   - **Another amount**: `openingMode: "CUSTOM"` and the typed amount in `openingFloatPaise`
   - **Add or deduct** (optional, any mode): `adjustmentPaise`, positive to add, negative to deduct. Show the result live: `start + adjustment`.
3. `POST /api/v1/pos/shifts/open`

```json
{ "openingFloatPaise": 0, "openingMode": "CARRY_FORWARD", "adjustmentPaise": -500, "note": "paid the milkman" }
```
The server opens the drawer at `start + adjustment` and keeps the choice. `openingFloatPaise` is only the typed amount for `CUSTOM` (send 0 otherwise). Resulting amount below 0 is `400` on `adjustmentPaise`.

**Reason rule.** A `note` (max 200) is required only for `CUSTOM` (another amount), even on the very first shift: `422 OPENING_NEEDS_NOTE` with `details.openingPaise` (and `details.previousClosingPaise` when there is an earlier closing). `CARRY_FORWARD` and `ZERO` never need a note, with or without an addition or deduction; a note may still be sent.

Old body `{ "openingFloatPaise": 100000 }` still works exactly as before (CUSTOM, no note).

`ShiftView` has four new fields: `openingMode`, `openingAdjustmentPaise`, `previousClosingPaise`, `openingNote`.

**Cash drawer maths changed slightly.** `expectedCashPaise` now also subtracts cash expenses and supplier payments paid from a CASH account, and adds cash hand-added to a CASH account, in the shift's time (shop-wide, whoever entered them). So an expense paid from the cash drawer no longer shows as a shortage when the day is closed.

## 2. Day close report (show it after the cashier closes the day)

`GET /api/v1/pos/reports/day-close?date=2026-11-21` (date optional, default today in India time). Staff (cashier and admin). It covers the whole shop, all cashiers, midnight to midnight.

```json
{ "date": "2026-11-21",
  "summary": { "bills": 42, "salesPaise": 1520000, "creditGivenPaise": 80000,
               "totalInPaise": 1490000, "totalOutPaise": 310000, "netPaise": 1180000,
               "inByCategory": { "SALE": 1400000, "CREDIT_REPAYMENT": 60000, "ONLINE_ORDER": 30000 },
               "outByCategory": { "EXPENSE": 150000, "SUPPLIER_PAYMENT": 120000, "REFUND": 40000 },
               "inByMode": { "CASH": 900000, "UPI": 450000, "CARD": 110000, "OTHER": 30000 } },
  "drawer": { "openingPaise": 250000, "cashInPaise": 960000, "cashOutPaise": 190000, "expectedClosingPaise": 1020000,
              "countedPaise": 1020000, "variancePaise": 0, "nextOpeningSuggestionPaise": 1020000 },
  "shifts": [ { "id": "...", "cashierName": "Ravi", "openedAt": "...", "openingFloatPaise": 250000, "openingMode": "CARRY_FORWARD",
                "openingAdjustmentPaise": 0, "previousClosingPaise": 250000, "openingNote": "", "closedAt": "...",
                "expectedCashPaise": 1020000, "countedCashPaise": 1020000, "variancePaise": 0, "closeNote": null } ],
  "entries": [ { "at": "2026-11-21T04:31:00Z", "direction": "IN", "category": "SALE", "description": "Bill VSM/26-27/000812",
                 "reference": "", "mode": "CASH", "amountPaise": 12500, "accountName": "Cash drawer", "accountKind": "CASH", "by": "Ravi" } ] }
```

- **`entries`** is the single list the client asked for: every money in and money out, oldest first, one row per payment line (a split bill has one row per mode). Categories: IN = `SALE`, `CREDIT_REPAYMENT`, `ONLINE_ORDER`, `OTHER_IN`; OUT = `REFUND`, `EXPENSE`, `SUPPLIER_PAYMENT`, `OTHER_OUT`. Credit given on a bill is not money in, so it only appears in `summary.creditGivenPaise`. Cancelled expenses do not appear.
- Screen layout: top cards (Sales, Total in, Total out, Net), the **Cash drawer** block as a list of steps (Opening + Cash in - Cash out = Expected, Counted, Difference, "Next day starts with"), then a filterable list of `entries` (tabs All / In / Out, filter by category). Colour IN green and OUT red.
- Show it automatically after `POST /pos/shifts/close` succeeds. The drawer `countedPaise` and `variancePaise` are filled from the last shift closed that day.
- Print: `GET /api/v1/pos/reports/day-close/receipt?width=32|48&date=` returns `{ width, text }` for a thermal printer, with the same sections.
- "Next day starts with" is `drawer.nextOpeningSuggestionPaise` (the counted cash); it matches what `opening-options` offers as carry forward.

## 3. Bank ledger and cash ledger

Each bank account and the cash drawer is a **money account**; its ledger is `GET /api/v1/admin/money-accounts/{id}/book?from&to&page&size` (admin). It returns `openingBalancePaise` and `lines.items[]` oldest first, each `{ at, type, direction (IN|OUT), amountPaise, sourceType, sourceId, description, balancePaise }`. `balancePaise` is the running balance. Show OUT as the payment (debit side of the money out) and IN as the receipt column.

**Opening balance:** `POST /admin/money-accounts/{id}/entries` `{ direction: "IN", amountPaise, note: "Opening balance", at }`.

**What lands in a ledger automatically** (`sourceType`):

| Event | Ledger | Entry |
|---|---|---|
| Supplier payment by CHEQUE, NEFT, RTGS, IMPS, UPI, CARD, BANK | the chosen BANK account | OUT, `SUPPLIER_PAYMENT`, description has the mode and cheque number or UTR |
| Supplier payment in CASH | the cash drawer (a CASH account) only | OUT, `SUPPLIER_PAYMENT` |
| Refund received from a supplier | the chosen account | IN, `SUPPLIER_REFUND` |
| Counter UPI or card sale | the account on the payment line | IN, `COUNTER_PAYMENT` |
| Paytm or Razorpay payments | the machine or gateway account, then the bank when the payout settles | IN `COUNTER_PAYMENT` or `ONLINE_PAYMENT`, then `SETTLEMENT` into the bank |
| Customer repays credit | the account on the repayment line (new) | IN, `CREDIT_REPAYMENT` |
| Expense | the chosen money account (any kind) | OUT, `EXPENSE` |
| Bank charges, interest, opening balance | the account | manual entry |

Cash receipts and cash payments are not entered anywhere by hand: they live in the CASH account's ledger, which is the **Cash ledger** (same endpoint, with the cash drawer account).

## 4. Choosing the bank account on a payment (screens to change)

Wherever money is paid or received, ask for the **mode** first.

- **CASH**: no account picker. The server uses the cash drawer. Send no `moneyAccountId` (or the cash account's id).
- **CHEQUE, NEFT, RTGS, IMPS, UPI, CARD, BANK**: show a **Bank account** picker (`GET /admin/money-accounts?kind=BANK&active=true`). Show the **cheque number** for CHEQUE and the **UTR / reference** for NEFT, RTGS, IMPS and UPI in the `reference` field (max 80).
  - Exactly one active bank account: preselect it.
  - Several: no default, make the choice required. If it is missing the server answers `400` on `moneyAccountId`: "choose the bank account: more than one is active" (admin switch below).
  - No bank account yet: the payment is saved unassigned, as before. Tell the owner to add the bank account under Money.

Calls that take `mode` and `moneyAccountId`:
- `POST /admin/purchases/{id}/payments` and the first payment inside `POST /admin/purchases` (`paymentMode`, `moneyAccountId`)
- `POST /admin/suppliers/{id}/refunds`
- `POST /pos/credit/payments` lines: each payment line may carry `moneyAccountId` (UPI or card go to the chosen or default account, cash to the drawer)

Wrong account for the mode is `400` on `moneyAccountId`: CASH needs a cash account, bank modes need an active BANK account, a debit-note payment (`CREDIT_NOTE`) has none.

**Admin switch:** Configuration > Online payment > `bank.requireAccount` ("Choose the bank account on every bank payment"), default on. When off, a bank payment with several accounts and no choice is left unassigned instead of refused.

## 5. Screens to build

- **Bank ledger**: account picker, date range, opening balance row, table (Date, Description, Mode and reference, Receipt, Payment, Balance), closing balance, export. Use the `book` call above.
- **Cash ledger**: the same screen on the CASH account, shown also in the day close report.
- **Pay bill / supplier payment form**: mode, then bank account picker and cheque or UTR field as described.
- **Open shift**: the three choices with the adjustment and note (section 1).
- **Day close report**: section 2, shown right after Close shift, with a Print button.

## What to test

1. Pay a supplier by cheque from bank A and by NEFT from bank B: each ledger shows only its own debit and its balance falls by exactly that amount.
2. Pay in cash: it shows in the cash ledger and in no bank ledger.
3. With two bank accounts and no choice the form is blocked; with one it is preselected.
4. Close the day: the report lists the bills, a cash expense and a supplier payment, and the totals equal the sum of the lines.
5. Next day: carry forward or zero (with or without add/deduct) asks for no reason; another amount always asks for one.
