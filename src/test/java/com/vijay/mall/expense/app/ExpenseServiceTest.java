package com.vijay.mall.expense.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.expense.infra.ExpenseRepository;
import com.vijay.mall.expense.infra.ExpenseRepository.Expense;
import com.vijay.mall.expense.infra.ExpenseRepository.Head;
import com.vijay.mall.payment.app.MoneyAccountService;
import com.vijay.mall.payment.infra.MoneyAccountRepository.Account;
import com.vijay.mall.payroll.infra.PayrollRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ExpenseServiceTest {
  private static final Instant NOW = Instant.parse("2026-11-21T10:00:00Z");
  private final ExpenseRepository repo = mock(ExpenseRepository.class);
  private final MoneyAccountService accounts = mock(MoneyAccountService.class);
  private final PayrollRepository staff = mock(PayrollRepository.class);
  private final ExpenseService service = new ExpenseService(repo, staff, accounts, mock(AuditService.class), Clock.fixed(NOW, ZoneOffset.UTC));
  private final UUID actor = UUID.randomUUID();
  private final Head rent = new Head(UUID.randomUUID(), "Rent", true);

  @BeforeEach
  void heads() { when(repo.head(rent.id())).thenReturn(Optional.of(rent)); }

  private Account account(String kind, boolean active) {
    return new Account(UUID.randomUUID(), kind + " account", kind, "manual", "", null, null, active, "", NOW, NOW);
  }

  private Expense stored(UUID id, UUID accountId, Instant voidedAt) {
    return new Expense(id, rent.id(), "Rent", 500_000, accountId, "Cash drawer", "CASH", NOW, "", "", "", actor, NOW, voidedAt, null);
  }

  @Test
  void cashExpenseTakesTheAmountOutOfTheCashAccount() {
    Account cash = account("CASH", true);
    when(accounts.get(cash.id())).thenReturn(cash);
    when(repo.find(any())).thenAnswer(i -> Optional.of(stored(i.getArgument(0), cash.id(), null)));

    Expense e = service.add(actor, new ExpenseService.Input(rent.id(), 500_000, cash.id(), null, "Landlord", "", ""));

    ArgumentCaptor<String> source = ArgumentCaptor.forClass(String.class);
    verify(accounts).postFromSource(eq(actor), eq(cash.id()), eq("OUT"), eq(500_000L), eq(NOW), any(), eq("EXPENSE"), source.capture());
    assertThat(source.getValue()).isEqualTo(e.id().toString());
    verify(repo).insert(eq(e.id()), eq(rent.id()), eq(500_000L), eq(cash.id()), eq(NOW), eq("Landlord"), eq(""), eq(""), eq(actor), eq(NOW), org.mockito.ArgumentMatchers.isNull());
  }

  @Test
  void bankExpenseIsAccepted() {
    Account bank = account("BANK", true);
    when(accounts.get(bank.id())).thenReturn(bank);
    when(repo.find(any())).thenAnswer(i -> Optional.of(stored(i.getArgument(0), bank.id(), null)));
    service.add(actor, new ExpenseService.Input(rent.id(), 1_000, bank.id(), null, null, null, null));
    verify(accounts).postFromSource(eq(actor), eq(bank.id()), eq("OUT"), eq(1_000L), any(), any(), eq("EXPENSE"), any());
  }

  @Test
  void upiCardMachineAndGatewayAccountsCanPayToo() {
    for (String kind : new String[] {"UPI", "CARD_TERMINAL", "GATEWAY"}) {
      Account acc = account(kind, true);
      when(accounts.get(acc.id())).thenReturn(acc);
      when(repo.find(any())).thenAnswer(i -> Optional.of(stored(i.getArgument(0), acc.id(), null)));
      service.add(actor, new ExpenseService.Input(rent.id(), 700, acc.id(), null, null, null, null));
      verify(accounts).postFromSource(eq(actor), eq(acc.id()), eq("OUT"), eq(700L), any(), any(), eq("EXPENSE"), any());
    }
  }

  @Test
  void switchedOffAccountsAreRefused() {
    Account off = account("CASH", false);
    when(accounts.get(off.id())).thenReturn(off);
    assertThatThrownBy(() -> service.add(actor, new ExpenseService.Input(rent.id(), 100, off.id(), null, null, null, null)))
        .isInstanceOf(ApiException.class);
    verify(repo, never()).insert(any(), any(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void badAmountSwitchedOffHeadAndFutureDateAreRefused() {
    Account cash = account("CASH", true);
    when(accounts.get(cash.id())).thenReturn(cash);
    assertThatThrownBy(() -> service.add(actor, new ExpenseService.Input(rent.id(), 0, cash.id(), null, null, null, null))).isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> service.add(actor, new ExpenseService.Input(rent.id(), 100, cash.id(), NOW.plusSeconds(3 * 86400), null, null, null)))
        .isInstanceOf(ApiException.class);
    Head off = new Head(UUID.randomUUID(), "Old", false);
    when(repo.head(off.id())).thenReturn(Optional.of(off));
    assertThatThrownBy(() -> service.add(actor, new ExpenseService.Input(off.id(), 100, cash.id(), null, null, null, null))).isInstanceOf(ApiException.class);
  }

  @Test
  void cancelPutsTheMoneyBackOnce() {
    UUID id = UUID.randomUUID();
    UUID acc = UUID.randomUUID();
    when(repo.find(id)).thenReturn(Optional.of(stored(id, acc, null)), Optional.of(stored(id, acc, NOW)));
    when(repo.markVoided(eq(id), eq(NOW), eq("wrong entry"))).thenReturn(true);

    Expense e = service.cancel(actor, id, "wrong entry");

    verify(accounts).postFromSource(eq(actor), eq(acc), eq("IN"), eq(500_000L), eq(NOW), any(), eq("EXPENSE_VOID"), eq(id.toString()));
    assertThat(e.voidedAt()).isEqualTo(NOW);
  }

  @Test
  void cancellingAnAlreadyCancelledExpenseChangesNothing() {
    UUID id = UUID.randomUUID();
    when(repo.find(id)).thenReturn(Optional.of(stored(id, UUID.randomUUID(), NOW)));
    service.cancel(actor, id, "again");
    verify(accounts, never()).postFromSource(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any(), any());
  }

  @Test
  void cancelNeedsAReason() {
    UUID id = UUID.randomUUID();
    when(repo.find(id)).thenReturn(Optional.of(stored(id, UUID.randomUUID(), null)));
    assertThatThrownBy(() -> service.cancel(actor, id, " ")).isInstanceOf(ApiException.class);
  }

  @Test
  void duplicateHeadNameIsRefused() {
    when(repo.headNameTaken("Rent", null)).thenReturn(true);
    assertThatThrownBy(() -> service.createHead(actor, "Rent")).isInstanceOf(ApiException.class);
    verify(repo, times(0)).insertHead(any(), any(), any());
  }
}
