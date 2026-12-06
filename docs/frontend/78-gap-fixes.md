# 78. Gap fixes: day close, WhatsApp bill list, GST import, account book CSV

All paths are under `/api/v1`. Admin paths need the ADMIN role.

## Day close drawer (changed math, one new field)

`GET /pos/reports/day-close?date=yyyy-MM-dd` → `drawer` gains `betweenShiftsPaise`.

- `openingPaise`: the first shift's opening. For a shift opened the night before, it is the cash that drawer should have held at midnight.
- `betweenShiftsPaise`: when a shift opens, its opening minus the count of the shift it took over from. A drawer opened while another is still open adds its whole opening. Negative means cash was taken out between shifts (for example, by the owner).
- `expectedClosingPaise` = opening + betweenShifts + cashIn − cashOut.
- `countedPaise` / `variancePaise`: the sum of the drawers as they stand at the end. They are known only once every shift of that day is closed (null before).
- The report also lists shifts that were open during the day, including one opened the day before.
- New entry category `SUPPLIER_REFUND` (IN). An expense's `mode` is now the paying account's kind: `CASH`, `BANK`, `UPI`, `CARD_TERMINAL` or `GATEWAY`.

**Two drawers at once:** a shop cash movement (cash expense, supplier payment or refund, hand-entered cash entry) counts in the open shift of the person who entered it. When that person has no open shift, it counts in the earliest open shift. One expense is never taken out of two drawers.

## Starting a shift

`note` is required only for `openingMode: CUSTOM`; otherwise the server returns `422 OPENING_NEEDS_NOTE`. `CARRY_FORWARD` and `ZERO` never need a note, with or without `adjustmentPaise`.

## WhatsApp bills

- `GET /admin/bill-messages?status=PROBLEM|FAILED|PENDING|SENT|ALL&page=0&size=50` → `{items:[{saleId, invoiceNo, mobile, status, attempts, error, createdAt, sentAt, nextTryAt, totalPaise}], page, size, total, totalExact, hasMore}`.
  - PROBLEM (the default) = FAILED, plus PENDING messages that already have an error.
- `POST /admin/bill-messages/resend` `{saleIds:[...]}` (1 to 100) → `{queued}`. Bills already sent are skipped. When WhatsApp bills are switched off: `409 WHATSAPP_OFF`.
- `POST /admin/config/test/whatsapp` → `{ok, message}`. It checks the settings without sending anything, and names what is missing or unreachable, for example a public address on localhost, 192.168.x.x or plain http.

## GST/HSN master: import and update products

- `POST /admin/gst-master/import?apply=false|true`: multipart, field `file`, a CSV with the official master columns.
  - Response: `{rows, added:[ImportRow], changed:[ImportRow], unchanged, errors:[{line, message}], applied}`.
  - `ImportRow` = `{hsn, condition, description, oldGstPercent, newGstPercent, oldCessRate, newCessRate, effectiveFrom}`.
  - A row is matched on HSN + condition.
  - `apply=true` stores the new and changed rows only when no line has an error, all or nothing.
  - An unreadable file returns `422 GST_IMPORT_INVALID`.
- `GET /admin/gst-master/product-impact?hsn=1006,0401` → `{items:[{productId, productName, hsn, currentGstPercent, options:[{condition, conditionLabel, gstPercent, cessRate}]}]}`.
  - Without `hsn`, it lists every product whose saved rate is none of its HSN's master rates.
  - A product's HSN matches the longest master code it starts with.
- `POST /admin/gst-master/apply-to-products` `{items:[{productId, gstPercent}]}` → `{updated}`.
  - Only the rate changes; HSN, barcodes and PLU stay.
  - A rate the till does not accept returns 400.

Products never change rate on their own. After an import, the owner chooses which products get the new rate.

## Account book CSV

`GET /admin/money-accounts/{id}/book.csv?from=yyyy-MM-dd&to=yyyy-MM-dd` returns `text/csv` (UTF-8 with BOM, so Excel opens it). Columns: `Date,Type,Source,Description,In (Rs),Out (Rs),Balance (Rs)`, starting with an opening-balance line.

## Till shop settings

`GET /pos/shop` gains `bankRequireAccount`, the `bank.requireAccount` setting. When it is false, the payment forms may leave the bank account empty and the server uses the default account.

## Deploy

The api container's health check no longer needs wget: it uses bash's `/dev/tcp`, so Docker now reports the container as healthy.
