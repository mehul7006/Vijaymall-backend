package com.vijay.mall.payment.app;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.payment.infra.MoneyAccountRepository;
import com.vijay.mall.payment.infra.MoneyAccountRepository.Account;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The shop's money accounts (bank, gateway, UPI QR, card machine, cash drawer) and the rules that tag every receipt with one.
 */
@Service
public class MoneyAccountService {
  /** The kinds an account can have. */
  public static final Set<String> KINDS = Set.of("BANK", "GATEWAY", "UPI", "CARD_TERMINAL", "CASH");
  /** Kinds that are paid out into a bank account. */
  static final Set<String> SETTLING_KINDS = Set.of("GATEWAY", "UPI", "CARD_TERMINAL");
  /** Kinds a counter line of each mode may be tagged with. */
  private static final Map<String, Set<String>> KINDS_FOR_MODE = Map.of("CASH", Set.of("CASH"), "UPI", Set.of("UPI", "GATEWAY", "BANK"),
      "CARD", Set.of("CARD_TERMINAL", "GATEWAY", "BANK"));

  private static final Pattern IFSC = Pattern.compile("^[A-Z]{4}0[A-Z0-9]{6}$");

  /** Fields the admin sends to create or change an account; {@code ifsc} is for BANK accounts only. */
  public record Input(String name, String kind, String provider, String identifier, String ifsc, UUID settlesToAccountId, String note) {}

  private final MoneyAccountRepository repo;
  private final RuntimeSettings settings;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the service. */
  public MoneyAccountService(MoneyAccountRepository repo, RuntimeSettings settings, AuditService audit, Clock clock) {
    this.repo = repo;
    this.settings = settings;
    this.audit = audit;
    this.clock = clock;
  }

  /** Accounts A to Z; every filter optional. */
  public Page<Account> list(String kind, Boolean active, String q, int page, int size) {
    String k = kind == null || kind.isBlank() ? null : kind.strip().toUpperCase(Locale.ROOT);
    if (k != null && !KINDS.contains(k)) throw ApiException.validation("kind", "BANK, GATEWAY, UPI, CARD_TERMINAL or CASH");
    return repo.page(k, active, q == null || q.isBlank() ? null : q.strip(), Math.max(0, page), Page.clampSize(size));
  }

  /** The accounts with these ids, keyed by id (unknown ids are left out). */
  public Map<UUID, Account> byIds(List<UUID> ids) { return repo.findAll(ids); }

  /** One account, or 404. */
  public Account get(UUID id) { return repo.find(id).orElseThrow(() -> ApiException.notFound("Money account")); }

  /**
   * Creates an account.
   * @throws ApiException 400 with the bad field in {@code fields}; 409 {@code DUPLICATE_ACCOUNT_NAME}
   */
  @Transactional
  public Account create(UUID actor, Input in) {
    Account a = build(UUID.randomUUID(), in, true, clock.instant());
    if (repo.nameTaken(a.name(), null)) throw duplicate();
    repo.insert(a);
    audit.log(actor, "CREATE", "money_account", a.id(), a.name() + " kind=" + a.kind());
    return get(a.id());
  }

  /**
   * Changes an account's name, provider, identifier, settles-to account and note. The kind can only change while nothing uses the
   * account yet, because every old receipt would change meaning.
   */
  @Transactional
  public Account update(UUID actor, UUID id, Input in) {
    Account old = get(id);
    Account a = build(id, in, old.active(), old.createdAt());
    if (!a.kind().equals(old.kind()) && repo.referenced(id)) {
      throw ApiException.conflict("ACCOUNT_IN_USE", "The kind cannot change while payments or accounts use this account", Map.of("fields", Map.of("kind", "in use")));
    }
    if (a.settlesToAccountId() != null && a.settlesToAccountId().equals(id)) throw ApiException.validation("settlesToAccountId", "an account cannot settle into itself");
    if (repo.nameTaken(a.name(), id)) throw duplicate();
    repo.update(a, clock.instant());
    // paid "straight into the bank" needs a bank to go to
    if (old.directToBank() && (a.settlesToAccountId() == null || !SETTLING_KINDS.contains(a.kind()))) repo.setDirectToBank(id, false, clock.instant());
    audit.log(actor, "UPDATE", "money_account", id, a.name() + " kind=" + a.kind());
    return get(id);
  }

  /** Stops offering the account for new receipts; old receipts keep pointing at it. The last active cash account cannot be switched off. */
  @Transactional
  public Account deactivate(UUID actor, UUID id) {
    Account a = get(id);
    if (!a.active()) return a;
    if ("CASH".equals(a.kind()) && repo.countActive("CASH") <= 1) {
      throw ApiException.conflict("LAST_CASH_ACCOUNT", "Keep at least one active cash account", Map.of());
    }
    if (repo.hasActiveFeeders(id)) {
      throw ApiException.conflict("ACCOUNT_IN_USE", "Active accounts still settle into this one", Map.of());
    }
    repo.setActive(id, false, clock.instant());
    audit.log(actor, "DEACTIVATE", "money_account", id, a.name());
    return get(id);
  }

  /** Switches a deactivated account on again. */
  @Transactional
  public Account activate(UUID actor, UUID id) {
    Account a = get(id);
    if (a.active()) return a;
    repo.setActive(id, true, clock.instant());
    audit.log(actor, "ACTIVATE", "money_account", id, a.name());
    return get(id);
  }

  /** Removes an account nobody has used; an account any receipt, settlement or other account refers to is kept ({@code 409 ACCOUNT_IN_USE}). */
  @Transactional
  public void delete(UUID actor, UUID id) {
    Account a = get(id);
    if (repo.referenced(id)) {
      throw ApiException.conflict("ACCOUNT_IN_USE", "This account has history: deactivate it instead of deleting it", Map.of());
    }
    repo.delete(id);
    audit.log(actor, "DELETE", "money_account", id, a.name());
  }

  /**
   * The CARD_TERMINAL account of a vendor machine, created or brought up to date; calling it again with the same terminal changes nothing
   * more. A name another account already has gets the terminal id appended.
   *
   * @param settlesToAccountId the BANK account the machine pays out into, or null
   * @param active whether the account is on; the machine and its account always agree
   */
  @Transactional
  public Account ensureTerminalAccount(UUID actor, String provider, String terminalId, String name, UUID settlesToAccountId, boolean active) {
    Optional<Account> old = repo.findByIdentifier("CARD_TERMINAL", provider, terminalId);
    String unique = repo.nameTaken(name, old.map(Account::id).orElse(null)) ? name + " (" + terminalId + ")" : name;
    Account saved = old.isPresent() ? update(actor, old.get().id(), new Input(unique, "CARD_TERMINAL", provider, terminalId, null, settlesToAccountId, old.get().note()))
        : create(actor, new Input(unique, "CARD_TERMINAL", provider, terminalId, null, settlesToAccountId, "Card machine"));
    if (saved.active() == active) return saved;
    return active ? activate(actor, saved.id()) : deactivate(actor, saved.id());
  }

  /**
   * The account for settlements of a provider: the configured gateway account when it is that provider's, else the provider's first active
   * gateway account, else its first active card machine or UPI account; empty when it has none.
   */
  public Optional<UUID> settlementAccountFor(String provider) {
    Optional<UUID> configured = parse(settings.get(Settings.PAYMENT_GATEWAY_ACCOUNT)).flatMap(repo::find).filter(Account::active)
        .filter(a -> a.provider().equals(provider)).map(Account::id);
    if (configured.isPresent()) return configured;
    Optional<UUID> gateway = repo.firstActive("GATEWAY", provider).map(Account::id);
    return gateway.isPresent() ? gateway : repo.firstActiveCounter(provider).map(Account::id);
  }

  /** Largest amount one hand-entered movement may carry: 10 crore rupees. */
  public static final long MAX_ENTRY_PAISE = 10_000_000_000L;

  /**
   * Adds a hand-entered movement to an account (an opening balance, a bank charge, interest).
   * @param direction IN or OUT
   * @param at when it happened; null means now
   * @throws ApiException 400 on a bad direction, amount or note; 404 for an unknown account
   */
  @Transactional
  public MoneyAccountRepository.Entry addEntry(UUID actor, UUID accountId, String direction, long amountPaise, Instant at, String note) {
    return addEntry(actor, accountId, direction, amountPaise, at, note, null);
  }

  /** What a hand-entered movement is; each goes one way only, except a balance correction or opening balance. */
  public static final Map<String, String> ENTRY_CATEGORIES = Map.ofEntries(Map.entry("BANK_CHARGE", "OUT"), Map.entry("INTEREST", "IN"),
      Map.entry("OWNER_IN", "IN"), Map.entry("OWNER_OUT", "OUT"), Map.entry("LOAN_IN", "IN"), Map.entry("LOAN_OUT", "OUT"),
      Map.entry("TRANSFER_IN", "IN"), Map.entry("TRANSFER_OUT", "OUT"), Map.entry("OTHER_IN", "IN"), Map.entry("OTHER_OUT", "OUT"),
      Map.entry("OPENING", ""), Map.entry("BALANCE_CORRECTION", ""));

  /**
   * Adds a hand-entered movement with a {@code category} from {@link #ENTRY_CATEGORIES} (or null for none).
   * @throws ApiException 400 when the category is unknown or goes the other way
   */
  @Transactional
  public MoneyAccountRepository.Entry addEntry(UUID actor, UUID accountId, String direction, long amountPaise, Instant at, String note, String category) {
    get(accountId);
    String cat = category == null || category.isBlank() ? null : category.strip().toUpperCase(Locale.ROOT);
    String dir = direction == null ? "" : direction.strip().toUpperCase(Locale.ROOT);
    String text = note == null ? "" : note.strip();
    Map<String, String> problems = new LinkedHashMap<>();
    if (!dir.equals("IN") && !dir.equals("OUT")) problems.put("direction", "IN or OUT");
    if (amountPaise <= 0 || amountPaise > MAX_ENTRY_PAISE) problems.put("amountPaise", "must be between 1 and " + MAX_ENTRY_PAISE);
    if (text.length() > 200) problems.put("note", "at most 200 characters");
    if (cat != null && !ENTRY_CATEGORIES.containsKey(cat)) problems.put("category", "unknown");
    else if (cat != null && !ENTRY_CATEGORIES.get(cat).isEmpty() && !ENTRY_CATEGORIES.get(cat).equals(dir)) {
      problems.put("direction", ENTRY_CATEGORIES.get(cat).equals("IN") ? "this is money in" : "this is money out");
    }
    if (problems.size() == 1) {
      var only = problems.entrySet().iterator().next();
      throw ApiException.validation(only.getKey(), only.getValue());
    }
    if (!problems.isEmpty()) throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Please check the highlighted fields", Map.of("fields", problems));
    Instant now = clock.instant();
    var e = new MoneyAccountRepository.Entry(UUID.randomUUID(), accountId, at == null ? now : at, dir, amountPaise, null, null, text, actor, cat);
    repo.insertEntry(e, now);
    audit.log(actor, "MONEY_ENTRY", "money_account", accountId, dir + " amountPaise=" + amountPaise + (cat == null ? "" : " " + cat));
    return e;
  }

  /**
   * Says whether a UPI QR, card machine or gateway is paid straight into the bank it settles to (a shop QR or soundbox: no payout file).
   * Its receipts then show in that bank's book as they come in, and payout files for it are not counted again.
   * @throws ApiException 400 when the account is of another kind or has no bank to settle to
   */
  @Transactional
  public Account setDirectToBank(UUID actor, UUID id, boolean on) {
    Account a = get(id);
    if (on && !SETTLING_KINDS.contains(a.kind())) throw ApiException.validation("directToBank", "only a UPI, card machine or gateway account");
    if (on && a.settlesToAccountId() == null) throw ApiException.validation("settlesToAccountId", "choose the bank it pays into first");
    repo.setDirectToBank(id, on, clock.instant());
    audit.log(actor, "UPDATE", "money_account", id, "directToBank=" + on);
    return get(id);
  }

  /**
   * Posts a movement for another module (an expense, say) under that module's own source, so it shows in the account's book. The same
   * source posted twice is stored once. The caller has checked the amount; the account must exist.
   * @param sourceType what created it, such as EXPENSE
   * @param sourceId the id of that record, as text
   */
  @Transactional
  public void postFromSource(UUID actor, UUID accountId, String direction, long amountPaise, Instant at, String note, String sourceType, String sourceId) {
    get(accountId);
    Instant now = clock.instant();
    repo.insertEntry(new MoneyAccountRepository.Entry(UUID.randomUUID(), accountId, at == null ? now : at, direction, amountPaise, sourceType, sourceId,
        note == null ? "" : note, actor), now);
  }

  /** Modes of payment that need no bank account: they move the cash drawer. */
  private static final String CASH_MODE = "CASH";
  /** The payment mode of a purchase paid with a debit note's credit: no money moves. */
  private static final String CREDIT_NOTE_MODE = "CREDIT_NOTE";

  /**
   * The account a payment to, or a receipt from, a supplier goes through. CASH goes through a cash account (the requested one, else the first
   * active cash account); a debit-note payment through none; every other mode (UPI, CARD, BANK, CHEQUE, NEFT, RTGS, IMPS) through an active BANK account:
   * the requested one, else the only active bank account. With several bank accounts the caller must say which ({@code bank.requireAccount}; when
   * that is off the priority bank account is used); with none the payment stays unassigned
   * (null), as before bank accounts existed.
   *
   * @param field the request field named in an error, such as {@code moneyAccountId}
   * @throws ApiException 400 on {@code field} when the account is unknown, switched off, of the wrong kind, or when a choice among bank accounts is needed
   */
  public UUID paymentAccount(String mode, UUID requested, String field) {
    if (CREDIT_NOTE_MODE.equals(mode)) {
      if (requested != null) throw ApiException.validation(field, "a debit note payment has no money account");
      return null;
    }
    boolean cash = CASH_MODE.equals(mode);
    String kind = cash ? "CASH" : "BANK";
    if (requested != null) {
      Account a = repo.find(requested).orElseThrow(() -> ApiException.validation(field, "no such money account"));
      if (!a.active()) throw ApiException.validation(field, "this money account is switched off");
      if (!kind.equals(a.kind())) throw ApiException.validation(field, cash ? "cash is paid from a cash account" : mode + " is paid from a bank account");
      return a.id();
    }
    List<Account> options = repo.activeForKinds(List.of(kind));
    if (options.size() == 1 || (cash && !options.isEmpty())) return options.getFirst().id();
    if (options.size() > 1 && settings.getBool(Settings.BANK_REQUIRE_ACCOUNT)) {
      throw ApiException.validation(field, "choose the bank account: more than one is active");
    }
    return cash ? null : priorityBank().orElse(null);
  }

  /** A hand-entered movement by id (used to answer a repeated request). */
  public Optional<MoneyAccountRepository.Entry> entry(UUID id) { return repo.findEntry(id); }

  private Account build(UUID id, Input in, boolean active, Instant created) {
    String name = in.name() == null ? "" : in.name().strip();
    if (name.isEmpty() || name.length() > 80) throw ApiException.validation("name", "1 to 80 characters");
    String kind = in.kind() == null ? "" : in.kind().strip().toUpperCase(Locale.ROOT);
    if (!KINDS.contains(kind)) throw ApiException.validation("kind", "BANK, GATEWAY, UPI, CARD_TERMINAL or CASH");
    String provider = in.provider() == null || in.provider().isBlank() ? "manual" : in.provider().strip().toLowerCase(Locale.ROOT);
    if (provider.length() > 40) throw ApiException.validation("provider", "at most 40 characters");
    String identifier = in.identifier() == null ? "" : in.identifier().strip();
    if (identifier.length() > 60) throw ApiException.validation("identifier", "at most 60 characters");
    String ifsc = in.ifsc() == null || in.ifsc().isBlank() ? null : in.ifsc().strip().toUpperCase(Locale.ROOT);
    if (ifsc != null && !"BANK".equals(kind)) throw ApiException.validation("ifsc", "only a BANK account has an IFSC code");
    if (ifsc != null && !IFSC.matcher(ifsc).matches()) throw ApiException.validation("ifsc", "4 letters, 0, then 6 letters or digits (for example HDFC0001234)");
    String note = in.note() == null ? "" : in.note().strip();
    if (note.length() > 300) throw ApiException.validation("note", "at most 300 characters");
    UUID settles = in.settlesToAccountId();
    if (settles != null) {
      if (!SETTLING_KINDS.contains(kind)) throw ApiException.validation("settlesToAccountId", "only a gateway, UPI or card terminal account settles into a bank");
      Account bank = repo.find(settles).orElseThrow(() -> ApiException.validation("settlesToAccountId", "no such account"));
      if (!"BANK".equals(bank.kind()) || !bank.active()) throw ApiException.validation("settlesToAccountId", "must be an active BANK account");
    }
    return new Account(id, name, kind, provider, identifier, ifsc, settles, active, note, created, created);
  }

  private static ApiException duplicate() {
    return ApiException.conflict("DUPLICATE_ACCOUNT_NAME", "An account with this name already exists", Map.of("fields", Map.of("name", "already used")));
  }

  // ---------- tagging receipts ----------
  /**
   * The account an online payment of this provider is received in: the one named in the {@code payment.gatewayAccountId} setting,
   * else the first active GATEWAY account of that provider; empty when neither exists (the payment is then Unassigned).
   */
  public Optional<UUID> gatewayAccountFor(String provider) {
    Optional<UUID> configured = parse(settings.get(Settings.PAYMENT_GATEWAY_ACCOUNT)).flatMap(repo::find).filter(Account::active).map(Account::id);
    return configured.isPresent() ? configured : repo.firstActive("GATEWAY", provider).map(Account::id);
  }

  /**
   * The account for one counter payment line.
   * @param mode CASH, UPI, CARD or CREDIT
   * @param requested the account the till named, or null
   * @param field the request field for an error such as {@code payments[0].moneyAccountId}
   * @param keepInactive true for an offline bill replayed after the account was switched off: it is accepted, not refused
   * @return the account to store: the requested one, else the default for the mode (setting, or the cash drawer for CASH), else null
   * @throws ApiException 400 on {@code field} when the account does not exist, is switched off, or does not fit the mode
   */
  public UUID counterAccount(String mode, UUID requested, String field, boolean keepInactive) {
    if ("CREDIT".equals(mode) || "ADVANCE".equals(mode)) {
      if (requested != null) throw ApiException.validation(field, mode.toLowerCase(java.util.Locale.ROOT) + " has no money account");
      return null;
    }
    if (requested != null) {
      Account a = repo.find(requested).orElseThrow(() -> ApiException.validation(field, "no such money account"));
      if (!a.active() && !keepInactive) throw ApiException.validation(field, "this money account is switched off");
      if (!KINDS_FOR_MODE.getOrDefault(mode, Set.of()).contains(a.kind()) && !upiOnMachine(mode, a)) throw ApiException.validation(field, a.kind() + " cannot receive " + mode);
      return a.id();
    }
    Optional<UUID> configured = parse(settings.get(defaultSetting(mode))).flatMap(repo::find).filter(Account::active).map(Account::id);
    if (configured.isPresent()) return configured.get();
    return "CASH".equals(mode) ? repo.firstActive("CASH", null).map(Account::id).orElse(null) : null;
  }

  /** The bank account for money no account was chosen for: the shop's priority one, else the first active bank account; empty without any. */
  public Optional<UUID> priorityBank() {
    Optional<UUID> chosen = parse(settings.get(Settings.BANK_PRIORITY_ACCOUNT)).flatMap(repo::find).filter(a -> a.active() && "BANK".equals(a.kind())).map(Account::id);
    return chosen.isPresent() ? chosen : repo.firstActive("BANK", null).map(Account::id);
  }

  /** The account money is received in: as {@link #counterAccount}, and UPI or card money that is left without one goes to the {@link #priorityBank}. */
  public UUID receiptAccount(String mode, UUID requested, String field, boolean keepInactive) {
    UUID account = counterAccount(mode, requested, field, keepInactive);
    return account != null || !("UPI".equals(mode) || "CARD".equals(mode)) ? account : priorityBank().orElse(null);
  }

  /** Bank money recorded without an account: how many entries, and the money in and out. */
  public MoneyAccountRepository.Untagged untagged() { return repo.untagged(); }

  /**
   * Gives every past UPI, card and bank entry that has no account to one active bank account, so it shows in that bank's statement.
   * Counter payments already inside a settlement are left alone (their money reaches the bank with the payout).
   *
   * @return what was moved
   */
  @Transactional
  public MoneyAccountRepository.Untagged assignUntagged(UUID actor, UUID bankId) {
    Account bank = get(bankId);
    if (!bank.active() || !"BANK".equals(bank.kind())) throw ApiException.validation("id", "choose an active bank account");
    MoneyAccountRepository.Untagged before = repo.untagged();
    int moved = repo.assignUntagged(bankId);
    audit.log(actor, "ASSIGN_UNTAGGED", "money_account", bankId, moved + " entries, in " + before.inPaise() + ", out " + before.outPaise());
    return before;
  }

  /** A machine that gets the amount from the till (not a manual one) also shows a UPI QR, so a UPI line may go to its account. */
  private static boolean upiOnMachine(String mode, Account a) {
    return "UPI".equals(mode) && "CARD_TERMINAL".equals(a.kind()) && !"manual".equalsIgnoreCase(a.provider());
  }

  /** One way the cashier can take a payment: a vendor, optionally a terminal, and the account the money lands in. */
  public record Channel(String mode, UUID moneyAccountId, String provider, String name, String terminalId, String kind, @JsonProperty("default") boolean isDefault) {}

  /** The active channels per mode (CASH, UPI, CARD), with the shop's default of each mode flagged (a mode with a single channel and no saved default flags that one). */
  public List<Channel> channels() {
    List<Channel> out = new ArrayList<>();
    for (String mode : List.of("CASH", "UPI", "CARD")) {
      Optional<UUID> configured = parse(settings.get(defaultSetting(mode)));
      List<Account> accs = repo.activeForKinds(KINDS_FOR_MODE.get(mode).stream().filter(k -> !"BANK".equals(k)).toList());
      if ("UPI".equals(mode)) {
        accs = Stream.concat(accs.stream(), repo.activeForKinds(List.of("CARD_TERMINAL")).stream().filter(a -> upiOnMachine(mode, a))).toList();
      }
      boolean any = accs.stream().anyMatch(a -> configured.filter(a.id()::equals).isPresent());
      for (int i = 0; i < accs.size(); i++) {
        Account a = accs.get(i);
        boolean def = any ? configured.filter(a.id()::equals).isPresent() : i == 0 && ("CASH".equals(mode) || accs.size() == 1);
        out.add(new Channel(mode, a.id(), a.provider(), a.name(), a.identifier().isEmpty() ? null : a.identifier(), a.kind(), def));
      }
    }
    return out;
  }

  private static Settings.Def defaultSetting(String mode) {
    return switch (mode) {
      case "CASH" -> Settings.POS_DEFAULT_ACCOUNT_CASH;
      case "UPI" -> Settings.POS_DEFAULT_ACCOUNT_UPI;
      default -> Settings.POS_DEFAULT_ACCOUNT_CARD;
    };
  }

  /** The account a refund of a counter bill's line of this mode follows: the account of a bill line of the same mode, else the mode's default. */
  public UUID refundAccount(String mode, List<UUID> billAccountsOfMode) {
    return billAccountsOfMode.stream().filter(Objects::nonNull).findFirst().orElseGet(() -> receiptAccount(mode, null, "refunds", true));
  }

  private static Optional<UUID> parse(String text) {
    try {
      return text == null || text.isBlank() ? Optional.empty() : Optional.of(UUID.fromString(text.strip()));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }
}
