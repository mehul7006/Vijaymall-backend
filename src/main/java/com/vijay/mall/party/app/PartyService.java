package com.vijay.mall.party.app;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.idem.AdminOps;
import com.vijay.mall.identity.domain.MobileNumbers;
import com.vijay.mall.identity.domain.User;
import com.vijay.mall.identity.infra.UserRepository;
import com.vijay.mall.party.infra.PartyRepository;
import com.vijay.mall.party.infra.PartyRepository.LedgerRow;
import com.vijay.mall.party.infra.PartyRepository.Movement;
import com.vijay.mall.party.infra.PartyRepository.Party;
import com.vijay.mall.party.infra.PartyRepository.PendingBill;
import com.vijay.mall.party.infra.PartyRepository.Totals;
import com.vijay.mall.party.infra.PartyRepository.Voucher;
import com.vijay.mall.party.infra.PartyRepository.VoucherBill;
import com.vijay.mall.payment.app.MoneyAccountService;
import com.vijay.mall.pos.app.CreditService;
import com.vijay.mall.pos.app.ShopService;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import com.vijay.mall.pos.domain.Money;
import com.vijay.mall.pos.infra.CreditRepository;
import com.vijay.mall.pos.infra.InvoiceCounterRepository;
import com.vijay.mall.purchasing.app.PurchaseService;
import com.vijay.mall.purchasing.app.SupplierCreditService;
import com.vijay.mall.purchasing.app.SupplierService;
import com.vijay.mall.purchasing.infra.SupplierLedgerRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Customer and supplier accounts. A balance above zero means the party has to pay the shop (Debtor); below zero the shop has to pay the party
 * (Creditor). Money received or paid is one voucher, counted once in the cash and bank books; adjusting it against bills never counts again. A
 * voucher is never deleted: cancelling it writes the opposite entry.
 */
@Service
public class PartyService {
  public static final String CUSTOMER = "CUSTOMER";
  public static final String SUPPLIER = "SUPPLIER";
  static final String IN = "IN";
  static final String OUT = "OUT";
  /** Rs 1 crore: anything above is a typing mistake. */
  public static final long MAX_AMOUNT = 1_000_000_000L;
  private static final int MAX_ROWS = 2000;
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd-MM-yyyy");

  /** An account to open. {@code openingSide} is DEBTOR (the party has to pay the shop) or CREDITOR (the shop has to pay the party). */
  @Schema(name = "PartyAccountInput")
  public record AccountInput(String name, String mobile, String address, String gstin, Boolean unregistered, String stateCode, Long openingPaise, String openingSide) {}

  /** An account as shown in lists: {@code standing} is DEBTOR, CREDITOR or NIL and {@code amountPaise} the balance without its sign. */
  @Schema(name = "PartyAccount")
  public record PartyView(String type, UUID id, String name, String mobile, String address, String gstin, boolean unregistered, long balancePaise, String standing,
                          long amountPaise, long pendingPaise, long advancePaise, Instant lastAt) {}

  /** A bill to adjust; without an amount as much of it as the money covers. */
  @Schema(name = "PartyBillInput")
  public record BillInput(UUID billId, Long amountPaise) {}

  /** Money received from (IN) or paid to (OUT) a party. {@code confirmExcess} answers the question asked when more is paid than the party is owed. */
  @Schema(name = "PartyVoucherInput")
  public record VoucherInput(String partyType, UUID partyId, String direction, long amountPaise, String mode, UUID moneyAccountId, String reference, String note,
                             LocalDate date, List<BillInput> bills, Boolean confirmExcess) {}

  /** A voucher with the bills it paid and the party's account as it is now. {@code onAccountPaise} is the part on no bill. */
  @Schema(name = "PartyVoucher")
  public record VoucherView(Voucher voucher, List<VoucherBill> bills, long onAccountPaise, PartyView party) {}

  /** A party's account for a period, oldest line first. {@code cut} says there are more lines than fit: choose a shorter period. */
  @Schema(name = "PartyLedger")
  public record Ledger(PartyView party, LocalDate from, LocalDate to, long openingPaise, long debitPaise, long creditPaise, long closingPaise, List<LedgerRow> rows,
                       boolean cut) {}

  /** Money in and out of one way of paying. */
  @Schema(name = "PartyModeTotal")
  public record ModeTotal(String mode, long receivedPaise, long paidPaise) {}

  /** The received and payment report. The totals include cancellations on their own side, as the day book does. */
  @Schema(name = "PartyDailyReport")
  public record Daily(LocalDate from, LocalDate to, List<Movement> rows, long receivedPaise, long paidPaise, List<ModeTotal> byMode, boolean cut) {}

  private final PartyRepository repo;
  private final CreditRepository credit;
  private final CreditService creditService;
  private final UserRepository users;
  private final SupplierService suppliers;
  private final SupplierLedgerRepository supplierLedger;
  private final SupplierCreditService supplierCredit;
  private final MoneyAccountService accounts;
  private final InvoiceCounterRepository counters;
  private final ShopService shop;
  private final AuditService audit;
  private final AdminOps ops;
  private final TransactionTemplate tx;
  private final Clock clock;

  /** Creates the service. */
  public PartyService(PartyRepository repo, CreditRepository credit, CreditService creditService, UserRepository users, SupplierService suppliers,
                      SupplierLedgerRepository supplierLedger, SupplierCreditService supplierCredit, MoneyAccountService accounts, InvoiceCounterRepository counters,
                      ShopService shop, AuditService audit, AdminOps ops, TransactionTemplate tx, Clock clock) {
    this.repo = repo;
    this.credit = credit;
    this.creditService = creditService;
    this.users = users;
    this.suppliers = suppliers;
    this.supplierLedger = supplierLedger;
    this.supplierCredit = supplierCredit;
    this.accounts = accounts;
    this.counters = counters;
    this.shop = shop;
    this.audit = audit;
    this.ops = ops;
    this.tx = tx;
    this.clock = clock;
  }

  private static String text(String v, int max, String field) {
    String t = v == null ? "" : v.strip();
    if (t.length() > max) throw ApiException.validation(field, "at most " + max + " characters");
    return t;
  }

  private static String type(String raw, boolean optional) {
    String t = raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT);
    if (t.isEmpty() && optional) return null;
    if (!CUSTOMER.equals(t) && !SUPPLIER.equals(t)) throw ApiException.validation("type", "CUSTOMER or SUPPLIER");
    return t;
  }

  private LocalDate today() { return LocalDate.now(clock.withZone(InvoiceNumbers.SHOP_ZONE)); }

  private static Instant start(LocalDate d) { return d.atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant(); }

  // ---------- reading ----------
  private static PartyView view(Party p) {
    return new PartyView(p.type(), p.id(), p.name(), p.mobile(), p.address(), p.gstin(), p.unregistered(), p.balancePaise(),
        p.balancePaise() > 0 ? "DEBTOR" : p.balancePaise() < 0 ? "CREDITOR" : "NIL", Math.abs(p.balancePaise()), p.pendingPaise(), p.advancePaise(), p.lastAt());
  }

  /** Accounts; {@code standing} is DEBTOR, CREDITOR, ADVANCE or blank for all. */
  public Page<PartyView> list(String type, String standing, String q, int page, int size) {
    String s = standing == null || standing.isBlank() ? null : standing.strip().toUpperCase(Locale.ROOT);
    if (s != null && !Set.of("DEBTOR", "CREDITOR", "ADVANCE").contains(s)) throw ApiException.validation("standing", "DEBTOR, CREDITOR or ADVANCE");
    String like = q == null || q.isBlank() ? null : "%" + text(q, 100, "q").toLowerCase(Locale.ROOT).replace("%", "").replace("_", "") + "%";
    Page<Party> p = repo.page(type(type, true), s, like, Math.max(0, page), Page.clampSize(size));
    return p.withItems(p.items().stream().map(PartyService::view).toList());
  }

  /** What all debtors owe and all creditors are owed. */
  public Totals totals(String type) { return repo.totals(type(type, true)); }

  /** One account; 404 when unknown. */
  public PartyView get(String type, UUID id) {
    return repo.find(type(type, false), id).map(PartyService::view).orElseThrow(() -> ApiException.notFound("Account"));
  }

  /** Bills still pending, of one party or of all. */
  public List<PendingBill> pending(String type, UUID id) { return pending(type, id, MAX_ROWS); }

  /** The same with at most {@code max} bills, for a download. */
  public List<PendingBill> pending(String type, UUID id, int max) { return repo.pending(type(type, true), id, max); }

  /** The party's account from {@code from} to {@code to}, both included (default: the last 12 months). */
  @Transactional(readOnly = true)
  public Ledger ledger(String type, UUID id, LocalDate from, LocalDate to) { return ledger(type, id, from, to, MAX_ROWS); }

  /** The same with at most {@code max} lines, for a download. */
  @Transactional(readOnly = true)
  public Ledger ledger(String type, UUID id, LocalDate from, LocalDate to, int max) {
    PartyView p = get(type, id);
    LocalDate t = to == null ? today() : to;
    LocalDate f = from == null ? t.minusYears(1) : from;
    if (f.isAfter(t)) throw ApiException.validation("from", "must not be after to");
    long opening = repo.opening(p.type(), id, start(f));
    List<LedgerRow> rows = repo.ledger(p.type(), id, start(f), start(t.plusDays(1)), opening, max + 1);
    boolean cut = rows.size() > max;
    if (cut) rows = rows.subList(0, max);
    long debit = rows.stream().mapToLong(LedgerRow::debitPaise).sum(), credits = rows.stream().mapToLong(LedgerRow::creditPaise).sum();
    return new Ledger(p, f, t, opening, debit, credits, opening + debit - credits, rows, cut);
  }

  /** Every receipt from and payment to customers and suppliers in a period (default today). */
  @Transactional(readOnly = true)
  public Daily daily(LocalDate from, LocalDate to) { return daily(from, to, MAX_ROWS); }

  /** The same with at most {@code max} entries, for a download. */
  @Transactional(readOnly = true)
  public Daily daily(LocalDate from, LocalDate to, int max) {
    LocalDate t = to == null ? (from == null ? today() : from) : to;
    LocalDate f = from == null ? t : from;
    if (f.isAfter(t)) throw ApiException.validation("from", "must not be after to");
    List<Movement> rows = repo.movements(start(f), start(t.plusDays(1)), max + 1);
    boolean cut = rows.size() > max;
    if (cut) rows = rows.subList(0, max);
    Map<String, long[]> modes = new LinkedHashMap<>();
    long in = 0, out = 0;
    for (Movement m : rows) {
      long[] v = modes.computeIfAbsent(m.mode(), _ -> new long[2]);
      if (IN.equals(m.direction())) { v[0] += m.amountPaise(); in += m.amountPaise(); }
      else { v[1] += m.amountPaise(); out += m.amountPaise(); }
    }
    return new Daily(f, t, rows, in, out, modes.entrySet().stream().map(e -> new ModeTotal(e.getKey(), e.getValue()[0], e.getValue()[1])).toList(), cut);
  }

  // ---------- accounts ----------
  /** Opens an account. Only the admin may give an opening balance. Once per idempotency key. */
  public PartyView create(UUID actor, boolean admin, String key, String type, AccountInput in) {
    String t = type(type, false);
    return ops.once(key, "party-create", actor, AdminOps.fingerprint(t, in), () -> tx.execute(_ -> CUSTOMER.equals(t) ? createCustomer(actor, admin, in) : createSupplier(actor, admin, in)),
        v -> v.id().toString(), ref -> get(t, UUID.fromString(ref)));
  }

  private static String customerName(String raw) {
    String name = text(raw, 120, "name").replaceAll("\\s+", " ");
    if (name.isEmpty()) throw ApiException.validation("name", "enter the customer's name");
    return name;
  }

  private PartyView createCustomer(UUID actor, boolean admin, AccountInput in) {
    String name = customerName(in.name());
    String mobile = MobileNumbers.normalize(in.mobile()).orElseThrow(() -> ApiException.validation("mobile", "enter a 10 digit mobile number"));
    String address = text(in.address(), 300, "address");
    Instant now = clock.instant();
    User u = users.findByMobile(mobile).orElse(null);
    if (u != null) {
      // a number the till only knows from a bill has no name yet: this names it instead of refusing it
      if (u.name() != null && !u.name().isBlank() || !User.CUSTOMER.equals(u.role())) {
        throw ApiException.conflict("CUSTOMER_MOBILE_EXISTS", "This mobile number already belongs to " + (u.name() == null || u.name().isBlank() ? "another account" : u.name()),
            Map.of("customerId", u.id(), "fields", Map.of("mobile", "already used")));
      }
    } else {
      u = users.insertCounterCustomer(mobile, now);
    }
    users.updateProfile(u.id(), name, mobile, now);
    credit.lock(u.id(), now); // opens the account row; also writes the new customer before the plain SQL below
    repo.saveCustomer(u.id(), name, address, now);
    audit.log(actor, "PARTY_CREATE", "customer", u.id(), name);
    opening(actor, admin, CUSTOMER, u.id(), in.openingPaise(), in.openingSide());
    return get(CUSTOMER, u.id());
  }

  private PartyView createSupplier(UUID actor, boolean admin, AccountInput in) {
    var s = suppliers.create(actor, new SupplierService.Input(text(in.name(), 120, "name"), in.gstin(), in.stateCode(), in.mobile(), text(in.address(), 300, "address"),
        null, null, null, Boolean.TRUE.equals(in.unregistered())));
    opening(actor, admin, SUPPLIER, s.id(), in.openingPaise(), in.openingSide());
    return get(SUPPLIER, s.id());
  }

  /** Changes a customer's name and address (a supplier is changed on its own endpoint). */
  @Transactional
  public PartyView updateCustomer(UUID actor, UUID id, String rawName, String rawAddress) {
    PartyView before = get(CUSTOMER, id);
    String name = customerName(rawName);
    repo.saveCustomer(id, name, text(rawAddress, 300, "address"), clock.instant());
    audit.log(actor, "PARTY_UPDATE", "customer", id, before.name() + " -> " + name);
    return get(CUSTOMER, id);
  }

  private void opening(UUID actor, boolean admin, String type, UUID id, Long amount, String side) {
    if (amount == null || amount == 0) return;
    if (!admin) throw forbidden("You do not have the right to enter an opening balance. Ask the admin.");
    move(actor, type, id, "OPENING", signed(amount, side, "openingPaise", "openingSide"), "Opening balance");
  }

  private static long signed(long amount, String side, String amountField, String sideField) {
    if (amount < 1 || amount > MAX_AMOUNT) throw ApiException.validation(amountField, "check the amount");
    String s = side == null ? "" : side.strip().toUpperCase(Locale.ROOT);
    if (!Set.of("DEBTOR", "CREDITOR").contains(s)) throw ApiException.validation(sideField, "DEBTOR or CREDITOR");
    return "DEBTOR".equals(s) ? amount : -amount;
  }

  /** Moves a party's balance without money: {@code delta} above zero makes the party owe more. */
  private void move(UUID actor, String type, UUID id, String kind, long delta, String note) {
    Instant now = clock.instant();
    if (CUSTOMER.equals(type)) {
      credit.lock(id, now);
      credit.append(id, kind, delta, null, null, null, null, note, actor, now);
      creditService.voucherMoved(id, kind, delta);
    } else {
      if (!supplierLedger.lockSupplier(id)) throw ApiException.notFound("Supplier");
      supplierLedger.moveAccount(id, kind, -delta, null, null, note, actor, now);
    }
    audit.log(actor, "PARTY_" + kind, type.toLowerCase(Locale.ROOT), id, "delta=" + delta + " " + note);
  }

  /** Enters the opening balance of an account that has none yet (admin); 409 {@code OPENING_EXISTS} when it has one. */
  public PartyView setOpening(UUID actor, String type, UUID id, long amount, String side) {
    PartyView p = get(type, id);
    try {
      tx.executeWithoutResult(_ -> move(actor, p.type(), id, "OPENING", signed(amount, side, "amountPaise", "side"), "Opening balance"));
    } catch (org.springframework.dao.DataIntegrityViolationException e) {
      throw ApiException.conflict("OPENING_EXISTS", "This account already has an opening balance: use a correction", Map.of());
    }
    return get(type, id);
  }

  /** Corrects a balance without money (admin); a reason is needed. {@code side} DEBTOR adds to what the party has to pay. */
  public PartyView adjust(UUID actor, String key, String type, UUID id, long amount, String side, String reason) {
    PartyView p = get(type, id);
    String why = text(reason, 200, "reason");
    if (why.isEmpty()) throw ApiException.validation("reason", "a reason is required");
    long delta = signed(amount, side, "amountPaise", "side");
    return ops.once(key, "party-adjust", actor, AdminOps.fingerprint(p.type(), id, delta, why), () -> {
      tx.executeWithoutResult(_ -> move(actor, p.type(), id, "ADJUST", delta, why));
      return get(type, id);
    }, v -> v.id().toString(), _ -> get(type, id));
  }

  private static ApiException forbidden(String message) { return new ApiException(HttpStatus.FORBIDDEN, "ADMIN_ONLY", message, Map.of()); }

  // ---------- vouchers ----------
  /** One voucher with its bills. */
  public VoucherView voucher(UUID id) {
    Voucher v = repo.voucher(id).orElseThrow(() -> ApiException.notFound("Voucher"));
    List<VoucherBill> bills = repo.bills(id);
    return new VoucherView(v, bills, v.amountPaise() - bills.stream().mapToLong(VoucherBill::amountPaise).sum(), get(v.partyType(), v.partyId()));
  }

  /**
   * Records money received from or paid to a party, all in one transaction and once per idempotency key.
   *
   * @throws ApiException 403 {@code ADMIN_ONLY} when a cashier pays out; 409 {@code EXCEEDS_BALANCE} when more is paid than the party is owed and
   *     {@code confirmExcess} is not set; 400 for a bad amount, mode, date or bill
   */
  public VoucherView record(UUID actor, boolean admin, String key, VoucherInput in) {
    if (key == null || key.isBlank()) throw ApiException.validation("Idempotency-Key", "header is required");
    String direction = in.direction() == null ? "" : in.direction().strip().toUpperCase(Locale.ROOT);
    if (!IN.equals(direction) && !OUT.equals(direction)) throw ApiException.validation("direction", "IN or OUT");
    if (OUT.equals(direction) && !admin) throw forbidden("You do not have the right to pay out money. Ask the admin.");
    return ops.once(key, "party-voucher", actor, AdminOps.fingerprint(in), () -> voucher(tx.execute(_ -> doRecord(actor, direction, in))), v -> v.voucher().id().toString(),
        ref -> voucher(UUID.fromString(ref)));
  }

  private UUID doRecord(UUID actor, String direction, VoucherInput in) {
    String type = type(in.partyType(), false);
    if (in.partyId() == null) throw ApiException.validation("partyId", "choose a customer or supplier");
    if (in.amountPaise() < 1 || in.amountPaise() > MAX_AMOUNT) throw ApiException.validation("amountPaise", "enter an amount");
    String mode = in.mode() == null ? "" : in.mode().strip().toUpperCase(Locale.ROOT);
    if (!PurchaseService.MODES.contains(mode)) throw ApiException.validation("mode", "CASH, UPI, CARD, BANK, CHEQUE, NEFT, RTGS or IMPS");
    String reference = text(in.reference(), 80, "reference"), note = text(in.note(), 200, "note");
    Instant now = clock.instant();
    LocalDate day = in.date() == null ? today() : in.date();
    if (day.isAfter(today())) throw ApiException.validation("date", "cannot be in the future");
    Instant at = day.equals(today()) ? now : day.atTime(12, 0).atZone(InvoiceNumbers.SHOP_ZONE).toInstant();
    boolean out = OUT.equals(direction);
    lock(type, in.partyId(), now);
    PartyView party = get(type, in.partyId()); // read after the lock, so the balance cannot move under the question below
    List<BillInput> asked = in.bills() == null ? List.of() : in.bills();
    if (!asked.isEmpty() && out == CUSTOMER.equals(type)) throw ApiException.validation("bills", "bills can be chosen when a customer pays or a supplier is paid");

    if (out) {
      long owed = Math.max(0, -party.balancePaise());
      if (in.amountPaise() > owed && !Boolean.TRUE.equals(in.confirmExcess())) {
        long more = in.amountPaise() - owed;
        throw ApiException.conflict("EXCEEDS_BALANCE", "You are paying Rs " + Money.plain(more) + " more than the balance. Continue?",
            Map.of("excessPaise", more, "balancePaise", owed));
      }
    }
    // customer money at the counter follows the till's accounts; everything else goes through a cash or bank account
    boolean counter = !out && CUSTOMER.equals(type) && Set.of("CASH", "UPI", "CARD").contains(mode);
    UUID account = counter ? accounts.receiptAccount(mode, in.moneyAccountId(), "moneyAccountId", false) : accounts.paymentAccount(mode, in.moneyAccountId(), "moneyAccountId");
    String fy = InvoiceNumbers.financialYear(at);
    String no = InvoiceNumbers.format(shop.get().invoicePrefix() + (out ? "-PV" : "-RV"), fy, counters.next(out ? "PAYMENT_VOUCHER" : "RECEIPT_VOUCHER", fy));
    UUID id = UUID.randomUUID();
    repo.insert(id, no, null, type, in.partyId(), direction, in.amountPaise(), mode, reference, account, note, at, null, actor, now);

    if (CUSTOMER.equals(type)) {
      long delta = out ? in.amountPaise() : -in.amountPaise();
      for (BillInput b : allocate(asked, in.amountPaise(), type, in.partyId())) {
        credit.addPending(b.billId(), -b.amountPaise());
        repo.insertBill(id, type, b.billId(), b.amountPaise());
      }
      String kind = out ? "PAID_OUT" : "RECEIVED";
      credit.append(in.partyId(), kind, delta, no, null, null, null, id, note, actor, now);
      creditService.voucherMoved(in.partyId(), kind, delta);
    } else if (out) {
      List<BillInput> bills = allocate(asked, in.amountPaise(), type, in.partyId());
      supplierLedger.moveAccount(in.partyId(), "VOUCHER", -in.amountPaise(), id, null, note, actor, now);
      for (BillInput b : bills) {
        supplierCredit.adjust(actor, in.partyId(), b.billId(), b.amountPaise(), id, no, now);
        repo.insertBill(id, type, b.billId(), b.amountPaise());
      }
    } else {
      supplierCredit.takeBack(actor, in.partyId(), in.amountPaise(), id, now);
    }
    audit.log(actor, out ? "PARTY_PAYMENT" : "PARTY_RECEIPT", "party_voucher", id, no + " " + party.name() + " " + mode + " " + in.amountPaise());
    return id;
  }

  private void lock(String type, UUID id, Instant now) {
    if (CUSTOMER.equals(type)) {
      if (users.findById(id).filter(u -> User.CUSTOMER.equals(u.role())).isEmpty()) throw ApiException.notFound("Customer");
      credit.lock(id, now);
    } else if (!supplierLedger.lockSupplier(id)) {
      throw ApiException.notFound("Supplier");
    }
  }

  /** Shares the money over the chosen bills in the order they were chosen, never more than a bill still needs or than there is. */
  private List<BillInput> allocate(List<BillInput> asked, long amount, String type, UUID partyId) {
    List<BillInput> out = new ArrayList<>();
    if (asked.isEmpty()) return out;
    Set<UUID> seen = new HashSet<>();
    for (BillInput b : asked) if (b == null || b.billId() == null || !seen.add(b.billId())) throw ApiException.validation("bills", "choose each bill once");
    if (SUPPLIER.equals(type)) supplierLedger.lockPurchases(List.copyOf(seen));
    Map<UUID, Long> pending = new LinkedHashMap<>();
    repo.pending(type, partyId, Integer.MAX_VALUE).forEach(p -> pending.put(p.billId(), p.pendingPaise()));
    long left = amount;
    for (BillInput b : asked) {
      Long need = pending.get(b.billId());
      if (need == null) throw ApiException.validation("bills", "a chosen bill has nothing pending: open the list again");
      if (b.amountPaise() != null && (b.amountPaise() < 1 || b.amountPaise() > need)) throw ApiException.validation("bills", "at most Rs " + Money.plain(need) + " is pending on a chosen bill");
      long take = b.amountPaise() == null ? Math.min(left, need) : b.amountPaise();
      if (take > left) throw ApiException.validation("bills", "the bills add up to more than the amount");
      if (take > 0) out.add(new BillInput(b.billId(), take));
      left -= take;
    }
    return out;
  }

  /**
   * Cancels a voucher (admin): the opposite entry is written now, the bills it paid are pending again, and the reason, user and time are kept.
   *
   * @throws ApiException 409 {@code ALREADY_CANCELLED} for a cancelled voucher or an entry that is itself a cancellation
   */
  @Transactional
  public VoucherView cancel(UUID actor, UUID id, String reason) {
    String why = text(reason, 200, "reason");
    if (why.isEmpty()) throw ApiException.validation("reason", "a reason is required");
    Voucher v = repo.voucher(id).orElseThrow(() -> ApiException.notFound("Voucher"));
    Instant now = clock.instant();
    lock(v.partyType(), v.partyId(), now);
    if (!repo.markCancelled(id, actor, why, now)) throw ApiException.conflict("ALREADY_CANCELLED", "This entry is already cancelled", Map.of());
    boolean wasIn = IN.equals(v.direction());
    UUID reversal = UUID.randomUUID();
    String no = v.voucherNo() + "-X";
    repo.insert(reversal, no, null, v.partyType(), v.partyId(), wasIn ? OUT : IN, v.amountPaise(), v.mode(), v.reference(), v.moneyAccountId(), why, now, id, actor, now);
    if (CUSTOMER.equals(v.partyType())) {
      for (VoucherBill b : repo.bills(id)) credit.addPending(b.billId(), b.amountPaise());
      long delta = wasIn ? v.amountPaise() : -v.amountPaise();
      credit.append(v.partyId(), "REVERSAL", delta, no, null, null, null, reversal, why, actor, now);
      creditService.voucherMoved(v.partyId(), "REVERSAL", delta);
    } else {
      long backOnBills = supplierLedger.cancelAdjustments(id, now);
      supplierLedger.moveAccount(v.partyId(), "VOUCHER", wasIn ? -v.amountPaise() : v.amountPaise() - backOnBills, reversal, null, why, actor, now);
    }
    audit.log(actor, "PARTY_VOUCHER_CANCEL", "party_voucher", id, v.voucherNo() + " " + why);
    return voucher(id);
  }

  /** The voucher as text for a thermal printer, {@code width} 32 or 48 characters. */
  public String print(UUID id, int width) {
    if (width != 32 && width != 48) throw ApiException.validation("width", "must be 32 or 48");
    VoucherView v = voucher(id);
    Voucher x = v.voucher();
    var s = shop.get();
    List<String> out = new ArrayList<>();
    for (String h : new String[] {s.shopName(), s.address(), s.phone().isBlank() ? "" : "Ph: " + s.phone(), s.gstin().isBlank() ? "" : "GSTIN: " + s.gstin()}) {
      wrap(h, width).forEach(l -> out.add(" ".repeat((width - l.length()) / 2) + l));
    }
    String rule = "-".repeat(width);
    out.add(rule);
    out.add(x.reversalOf() != null ? "CANCELLATION VOUCHER" : IN.equals(x.direction()) ? "RECEIPT VOUCHER" : "PAYMENT VOUCHER");
    if (x.cancelledAt() != null) out.add("*** CANCELLED ***");
    out.add("No: " + x.voucherNo());
    out.add("Date: " + DAY.format(x.at().atZone(InvoiceNumbers.SHOP_ZONE)));
    wrap((IN.equals(x.direction()) ? "Received from: " : "Paid to: ") + x.partyName(), width).forEach(out::add);
    if (!x.partyMobile().isBlank()) out.add("Mobile: " + x.partyMobile());
    out.add(rule);
    out.add(line("Amount (" + x.mode() + ")", Money.plain(x.amountPaise()), width));
    if (!x.reference().isBlank()) wrap("Ref: " + x.reference(), width).forEach(out::add);
    for (VoucherBill b : v.bills()) out.add(line("Bill " + b.billNo(), Money.plain(b.amountPaise()), width));
    if (!v.bills().isEmpty() && v.onAccountPaise() > 0) out.add(line("On account", Money.plain(v.onAccountPaise()), width));
    if (!x.note().isBlank()) wrap("Note: " + x.note(), width).forEach(out::add);
    out.add(rule);
    PartyView p = v.party();
    out.add(line("Balance now", Money.plain(p.amountPaise()) + ("NIL".equals(p.standing()) ? "" : "DEBTOR".equals(p.standing()) ? " Dr" : " Cr"), width));
    out.add("");
    out.add("");
    out.add(line("Receiver", "For the shop", width));
    return String.join("\n", out) + "\n";
  }

  private static String line(String left, String right, int width) {
    int room = width - right.length() - 1;
    String l = left.length() > room ? left.substring(0, Math.max(0, room)) : left;
    return l + " ".repeat(Math.max(1, width - l.length() - right.length())) + right;
  }

  private static List<String> wrap(String t, int width) {
    List<String> out = new ArrayList<>();
    StringBuilder b = new StringBuilder();
    for (String w : (t == null ? "" : t.strip()).split("\\s+")) {
      while (w.length() > width) {
        if (!b.isEmpty()) { out.add(b.toString()); b.setLength(0); }
        out.add(w.substring(0, width));
        w = w.substring(width);
      }
      if (!b.isEmpty() && b.length() + 1 + w.length() > width) { out.add(b.toString()); b.setLength(0); }
      if (!w.isEmpty()) b.append(b.isEmpty() ? "" : " ").append(w);
    }
    if (!b.isEmpty()) out.add(b.toString());
    return out;
  }
}
