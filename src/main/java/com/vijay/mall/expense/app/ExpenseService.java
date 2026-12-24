package com.vijay.mall.expense.app;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.expense.infra.ExpenseRepository;
import com.vijay.mall.expense.infra.ExpenseRepository.Expense;
import com.vijay.mall.expense.infra.ExpenseRepository.Filter;
import com.vijay.mall.expense.infra.ExpenseRepository.Head;
import com.vijay.mall.expense.infra.ExpenseRepository.HeadTotal;
import com.vijay.mall.payment.app.MoneyAccountService;
import com.vijay.mall.payroll.infra.PayrollRepository;
import com.vijay.mall.payroll.infra.PayrollRepository.Staff;
import com.vijay.mall.payment.infra.MoneyAccountRepository.Account;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Other expenses of the shop (rent, electricity, salary...). Each one is paid from any active money account the admin picks (cash drawer, bank, UPI, card machine
 * or online gateway) and lowers that account's
 * balance at once: the matching OUT entry is what the account's book and balance are built from. Cancelling an expense puts the money back
 * with an IN entry; nothing is deleted.
 */
@Service
public class ExpenseService {
  /** Kinds of money account an expense can be paid from. */
  public static final Set<String> PAYING_KINDS = Set.of("CASH", "BANK", "UPI", "CARD_TERMINAL", "GATEWAY");
  /** Source type of the OUT entry an expense posts. */
  public static final String SOURCE = "EXPENSE";
  /** Source type of the IN entry a cancelled expense posts. */
  public static final String SOURCE_VOID = "EXPENSE_VOID";

  /**
   * Fields of a new expense. {@code paidAt} defaults to now and may not be more than a day ahead. {@code staffId} is the worker a
   * salary is paid to: required under a salary head while any worker is on the staff list.
   */
  public record Input(UUID headId, long amountPaise, UUID moneyAccountId, Instant paidAt, String paidTo, String reference, String note,
                      UUID staffId) {
    /** An expense not paid to a worker. */
    public Input(UUID headId, long amountPaise, UUID moneyAccountId, Instant paidAt, String paidTo, String reference, String note) {
      this(headId, amountPaise, moneyAccountId, paidAt, paidTo, reference, note, null);
    }
  }

  /** True for a head salary is paid under: its name has the word "salary" in it (any case). */
  public static boolean isSalaryHead(String headName) { return headName != null && headName.toLowerCase(java.util.Locale.ROOT).contains("salary"); }

  private static final java.util.regex.Pattern STAFF_PAY =
      java.util.regex.Pattern.compile(ExpenseRepository.STAFF_PAY_WORDS, java.util.regex.Pattern.CASE_INSENSITIVE);

  /** True for a head only the admin may see and use: salary, wages or payroll. */
  public static boolean isStaffPayHead(String headName) { return headName != null && STAFF_PAY.matcher(headName).find(); }

  /** Expenses of a range with their total and the total per head. */
  public record Listing(Page<Expense> expenses, long totalPaise, List<HeadTotal> byHead) {}

  private final ExpenseRepository repo;
  private final PayrollRepository staff;
  private final MoneyAccountService accounts;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the service. */
  public ExpenseService(ExpenseRepository repo, PayrollRepository staff, MoneyAccountService accounts, AuditService audit, Clock clock) {
    this.repo = repo;
    this.staff = staff;
    this.accounts = accounts;
    this.audit = audit;
    this.clock = clock;
  }

  // ---------- heads ----------
  /** The heads A to Z; the admin sees all, a picker asks for active ones only. */
  public List<Head> heads(boolean activeOnly) { return repo.heads(activeOnly); }

  /** The heads this user may use: counter staff do not see the salary ones. */
  public List<Head> heads(boolean activeOnly, boolean admin) {
    return admin ? heads(activeOnly) : heads(activeOnly).stream().filter(h -> !isStaffPayHead(h.name())).toList();
  }

  /**
   * Adds a head.
   * @throws ApiException 400 on a bad name; 409 {@code DUPLICATE_HEAD_NAME}
   */
  @Transactional
  public Head createHead(UUID actor, String name) {
    String n = headName(name);
    if (repo.headNameTaken(n, null)) throw duplicateHead();
    UUID id = UUID.randomUUID();
    repo.insertHead(id, n, clock.instant());
    audit.log(actor, "CREATE", "expense_head", id, n);
    return repo.head(id).orElseThrow();
  }

  /**
   * Renames a head and switches it on or off. A switched-off head is no longer offered for new expenses; old ones keep it.
   * @param active null keeps the current state
   */
  @Transactional
  public Head updateHead(UUID actor, UUID id, String name, Boolean active) {
    Head old = repo.head(id).orElseThrow(() -> ApiException.notFound("Expense head"));
    String n = name == null ? old.name() : headName(name);
    if (repo.headNameTaken(n, id)) throw duplicateHead();
    repo.updateHead(id, n, active == null ? old.active() : active);
    audit.log(actor, "UPDATE", "expense_head", id, n + " active=" + (active == null ? old.active() : active));
    return repo.head(id).orElseThrow();
  }

  private static String headName(String name) {
    String n = name == null ? "" : name.strip();
    if (n.isEmpty() || n.length() > 60) throw ApiException.validation("name", "1 to 60 characters");
    return n;
  }

  private static ApiException duplicateHead() {
    return ApiException.conflict("DUPLICATE_HEAD_NAME", "An expense head with this name already exists", Map.of("fields", Map.of("name", "already used")));
  }

  // ---------- expenses ----------
  /**
   * Records an expense and takes the amount out of the chosen account.
   * @throws ApiException 400 with the bad field in {@code fields}; 404 for an unknown head or account
   */
  @Transactional
  public Expense add(UUID actor, Input in) {
    Instant now = clock.instant();
    Map<String, String> problems = new LinkedHashMap<>();
    if (in.headId() == null) problems.put("headId", "is required");
    if (in.amountPaise() <= 0 || in.amountPaise() > MoneyAccountService.MAX_ENTRY_PAISE) {
      problems.put("amountPaise", "must be between 1 and " + MoneyAccountService.MAX_ENTRY_PAISE);
    }
    if (in.moneyAccountId() == null) problems.put("moneyAccountId", "is required");
    String paidTo = text(in.paidTo());
    String reference = text(in.reference());
    String note = text(in.note());
    if (paidTo.length() > 100) problems.put("paidTo", "at most 100 characters");
    if (reference.length() > 100) problems.put("reference", "at most 100 characters");
    if (note.length() > 200) problems.put("note", "at most 200 characters");
    if (in.paidAt() != null && in.paidAt().isAfter(now.plus(Duration.ofDays(1)))) problems.put("paidAt", "cannot be in the future");
    fail(problems);

    Head head = repo.head(in.headId()).orElseThrow(() -> ApiException.validation("headId", "no such expense head"));
    if (!head.active()) throw ApiException.validation("headId", "this expense head is switched off");
    Account acc = accounts.get(in.moneyAccountId());
    if (!acc.active()) throw ApiException.validation("moneyAccountId", "this money account is switched off");
    if (!PAYING_KINDS.contains(acc.kind())) throw ApiException.validation("moneyAccountId", "pay an expense from cash, a bank, a UPI, a card machine or an online-payment account");
    UUID staffId = null;
    if (in.staffId() != null) {
      Staff worker = staff.find(in.staffId()).orElseThrow(() -> ApiException.validation("staffId", "no such staff member"));
      staffId = worker.id();
      if (paidTo.isEmpty()) paidTo = worker.name();
    } else if (isSalaryHead(head.name()) && staff.anyActive()) {
      throw ApiException.validation("staffId", "choose the staff member this salary is paid to");
    }

    UUID id = UUID.randomUUID();
    Instant paidAt = in.paidAt() == null ? now : in.paidAt();
    repo.insert(id, head.id(), in.amountPaise(), acc.id(), paidAt, paidTo, reference, note, actor, now, staffId);
    accounts.postFromSource(actor, acc.id(), "OUT", in.amountPaise(), paidAt, head.name() + (paidTo.isEmpty() ? "" : " - " + paidTo), SOURCE, id.toString());
    audit.log(actor, "EXPENSE", "expense", id, head.name() + " amountPaise=" + in.amountPaise() + " account=" + acc.name());
    return get(id);
  }

  /**
   * Records an expense for this user; counter staff cannot pay a worker.
   * @throws ApiException 403 when counter staff enter a salary; else as {@link #add(UUID, Input)}
   */
  @Transactional
  public Expense add(UUID actor, boolean admin, Input in) {
    if (!admin && (in.staffId() != null || (in.headId() != null && repo.head(in.headId()).filter(h -> isStaffPayHead(h.name())).isPresent()))) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have the right to enter a staff salary. Ask the admin.");
    }
    return add(actor, in);
  }

  /** One expense this user may see; for counter staff a salary is answered as not found. */
  public Expense get(UUID id, boolean admin) {
    Expense e = get(id);
    if (!admin && (e.staffId() != null || isStaffPayHead(e.headName()))) throw ApiException.notFound("Expense");
    return e;
  }

  /** One expense, or 404. */
  public Expense get(UUID id) { return repo.find(id).orElseThrow(() -> ApiException.notFound("Expense")); }

  /**
   * Cancels an expense and puts the money back into the account it came from. Cancelling twice is harmless.
   * @param reason why (required, at most 200 characters)
   */
  @Transactional
  public Expense cancel(UUID actor, UUID id, String reason) {
    Expense e = get(id);
    String why = text(reason);
    if (why.isEmpty() || why.length() > 200) throw ApiException.validation("reason", "1 to 200 characters");
    if (e.voidedAt() != null) return e;
    Instant now = clock.instant();
    if (repo.markVoided(id, now, why)) {
      accounts.postFromSource(actor, e.moneyAccountId(), "IN", e.amountPaise(), now, "Cancelled: " + e.headName(), SOURCE_VOID, id.toString());
      audit.log(actor, "EXPENSE_VOID", "expense", id, e.headName() + " amountPaise=" + e.amountPaise() + " reason=" + why);
    }
    return get(id);
  }

  /**
   * Expenses newest first with the total and the total per head for the same range.
   * @param from first day (included) as an instant, or null
   * @param to end of the range (not included), or null
   */
  public Listing list(UUID headId, UUID accountId, Instant from, Instant to, boolean includeVoided, int page, int size) {
    return list(headId, accountId, from, to, includeVoided, page, size, true);
  }

  /** The same list for this user: counter staff get no salaries, neither as rows nor inside the totals. */
  public Listing list(UUID headId, UUID accountId, Instant from, Instant to, boolean includeVoided, int page, int size, boolean admin) {
    if (from != null && to != null && !from.isBefore(to)) throw ApiException.validation("from", "must be before to");
    Filter f = new Filter(headId, accountId, from, to, includeVoided, !admin);
    return new Listing(repo.page(f, Math.max(0, page), Page.clampSize(size)), repo.total(f), repo.totalsByHead(f));
  }

  private static String text(String s) { return s == null ? "" : s.strip(); }

  private static void fail(Map<String, String> problems) {
    if (problems.isEmpty()) return;
    if (problems.size() == 1) {
      var only = problems.entrySet().iterator().next();
      throw ApiException.validation(only.getKey(), only.getValue());
    }
    throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Please check the highlighted fields", Map.of("fields", problems));
  }
}
