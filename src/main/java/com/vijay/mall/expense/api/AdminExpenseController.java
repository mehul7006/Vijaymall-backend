package com.vijay.mall.expense.api;

import io.swagger.v3.oas.annotations.media.Schema;
import com.vijay.mall.common.idem.AdminOps;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.common.security.StaffRight;
import com.vijay.mall.expense.app.ExpenseService;
import com.vijay.mall.expense.infra.ExpenseRepository.Expense;
import com.vijay.mall.expense.infra.ExpenseRepository.Head;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Other expenses of the shop and the heads they are filed under. Counter staff may see and add expenses, but staff salaries only with the right for them. */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminExpenseController {
  /**
   * Request body of a new expense. {@code paidAt} defaults to now. Pay from any active money account: CASH, BANK, UPI, CARD_TERMINAL or
   * GATEWAY. {@code staffId} is the worker a salary is paid to (required under a salary head while there is staff).
   */
  public record ExpenseBody(UUID headId, long amountPaise, UUID moneyAccountId, Instant paidAt, String paidTo, String reference, String note,
                            UUID staffId) {}

  /** Request body of a new head or a change to one: {@code active} left out keeps it as it is, {@code name} left out keeps the name. */
  public record HeadBody(String name, Boolean active) {}

  /** Request body of a cancel. */
  @Schema(name = "ExpenseCancelBody")
  public record CancelBody(String reason) {}

  private final ExpenseService expenses;
  private AdminOps ops;

  /** Creates the controller. */
  public AdminExpenseController(ExpenseService expenses) { this.expenses = expenses; }

  /** Makes repeats of a create with the same Idempotency-Key harmless (plain unit tests build the controller without it). */
  @Autowired(required = false)
  void setOps(AdminOps ops) { this.ops = ops; }

  /** The expense heads A to Z. {@code activeOnly=true} is for the picker on the add-expense form. */
  @GetMapping("/expense-heads")
  public List<Head> heads(@RequestParam(defaultValue = "false") boolean activeOnly) { return expenses.heads(activeOnly, CurrentUser.can(StaffRight.SALARY)); }

  /** Adds a head (for example "Packing material"). */
  @PostMapping("/expense-heads")
  @ResponseStatus(HttpStatus.CREATED)
  public Head createHead(@RequestBody HeadBody b) { return expenses.createHead(CurrentUser.id(), b.name()); }

  /** Renames a head or switches it on or off. */
  @PutMapping("/expense-heads/{id}")
  public Head updateHead(@PathVariable UUID id, @RequestBody HeadBody b) { return expenses.updateHead(CurrentUser.id(), id, b.name(), b.active()); }

  /**
   * Expenses newest first with {@code totalPaise} and {@code byHead} for the same filter. {@code from} and {@code to} are days (both included,
   * India time); cancelled expenses are left out unless {@code includeCancelled=true}.
   */
  @GetMapping("/expenses")
  public ExpenseService.Listing list(@RequestParam(required = false) UUID headId, @RequestParam(required = false) UUID moneyAccountId,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                     @RequestParam(defaultValue = "false") boolean includeCancelled, @RequestParam(defaultValue = "0") int page,
                                     @RequestParam(defaultValue = "20") int size) {
    Instant f = from == null ? null : from.atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant();
    Instant t = to == null ? null : to.plusDays(1).atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant();
    return expenses.list(headId, moneyAccountId, f, t, includeCancelled, page, size, CurrentUser.can(StaffRight.SALARY));
  }

  /** One expense. */
  @GetMapping("/expenses/{id}")
  public Expense get(@PathVariable UUID id) { return expenses.get(id, CurrentUser.can(StaffRight.SALARY)); }

  /**
   * Records an expense. The amount leaves the chosen money account straight away, so that account's balance and book change.
   * With an Idempotency-Key a repeat returns the first expense instead of paying twice.
   */
  @PostMapping("/expenses")
  @ResponseStatus(HttpStatus.CREATED)
  public Expense add(@RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody ExpenseBody b) {
    UUID actor = CurrentUser.id();
    boolean admin = CurrentUser.can(StaffRight.SALARY);
    return AdminOps.run(ops, key, "expense", actor, AdminOps.fingerprint(b),
        () -> expenses.add(actor, admin, new ExpenseService.Input(b.headId(), b.amountPaise(), b.moneyAccountId(), b.paidAt(), b.paidTo(), b.reference(), b.note(), b.staffId())),
        e -> e.id().toString(), id -> expenses.get(UUID.fromString(id), admin));
  }

  /** Cancels an expense (a reason is required) and puts the money back into its account. Cancelling again changes nothing. */
  @PostMapping("/expenses/{id}/cancel")
  public Expense cancel(@PathVariable UUID id, @RequestBody CancelBody b) {
    expenses.get(id, CurrentUser.can(StaffRight.SALARY)); // 404 for a salary the caller may not see
    return expenses.cancel(CurrentUser.id(), id, b.reason());
  }
}
