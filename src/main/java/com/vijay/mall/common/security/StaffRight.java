package com.vijay.mall.common.security;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * What the admin can allow or refuse a cashier with a tick. Each right lists the endpoints it opens ({@code METHODS path}, below
 * {@code /api/v1}). An endpoint under /admin that no right lists is for the admin only, so a new endpoint is closed to cashiers until it is
 * added here. When several patterns fit a request the most specific one decides.
 */
public enum StaffRight {
  // ---- sales
  ORDERS("sales", true, null, "GET,POST /admin/orders/**"),
  POS("sales", true, null, "GET,POST,PUT,PATCH,DELETE /pos/**", "GET /pos/payment-channels", "GET /pos/products"),
  SALES_RETURN("sales", true, null, "POST /pos/sales/*/returns", "POST /pos/sales/*/returns/preview", "POST /admin/orders/*/returns",
      "POST /admin/orders/*/returns/preview"),
  HOT_SALE("sales", false, null, "GET,POST /admin/hot-banners", "PUT,DELETE /admin/hot-banners/*", "PATCH /admin/products/hot-sale"),
  FLASH_SALES("sales", false, null, "GET,POST,PUT,PATCH,DELETE /admin/flash-sales/**"),
  COUPONS("sales", false, null, "GET,POST,PUT,DELETE /admin/coupons/**"),
  COINS("sales", false, null, "GET,POST,PUT,DELETE /admin/coin-rules/**", "GET,PUT /admin/coin-settings"),
  // ---- accounts
  ACCOUNTS("accounts", true, null, "GET /admin/parties/**", "POST /admin/parties/CUSTOMER", "POST /admin/parties/SUPPLIER", "PUT /admin/parties/CUSTOMER/*",
      "POST /admin/parties/vouchers", "GET /pos/payment-channels"),
  /** Paying out through a voucher is checked in the party service: receiving and paying share one endpoint. */
  PAY_MONEY("accounts", true, ACCOUNTS, "POST /admin/purchases/*/payments"),
  ACCOUNT_CORRECT("accounts", false, ACCOUNTS, "POST /admin/parties/*/*/opening", "POST /admin/parties/*/*/adjust", "POST /admin/parties/vouchers/*/cancel"),
  CREDIT("accounts", false, null, "GET,POST,PUT /admin/credit/**", "GET /admin/reports/credit/**"),
  CUSTOMERS("accounts", false, null, "GET,POST,PATCH /admin/customers/**"),
  // ---- purchases and expenses
  PURCHASES("purchases", true, null, "GET,POST /admin/purchases", "GET,PATCH /admin/purchases/*", "GET,POST /admin/purchases/*/attachment",
      "GET,POST /admin/purchases/*/returns", "POST /admin/stock/removals/*/supplier-return", "GET /admin/purchase-returns/**", "GET,POST /admin/suppliers", "GET,PUT /admin/suppliers/*",
      "GET /admin/suppliers/*/*", "GET /admin/suppliers/*/statement/export"),
  PURCHASE_MANAGE("purchases", false, PURCHASES, "DELETE /admin/purchases/*/attachment", "POST /admin/suppliers/*/activate",
      "POST /admin/suppliers/*/deactivate", "POST /admin/suppliers/*/refunds"),
  EXPENSES("purchases", true, null, "GET,POST /admin/expenses", "GET /admin/expenses/*", "GET /admin/expense-heads"),
  EXPENSE_MANAGE("purchases", false, EXPENSES, "POST /admin/expenses/*/cancel", "POST /admin/expense-heads", "PUT /admin/expense-heads/*"),
  /** Also shows salaries in the expense list. Who may sign in as staff stays with the admin. */
  SALARY("purchases", false, EXPENSES, "GET /admin/payroll/register/**", "GET,POST /admin/payroll/staff", "GET,PUT /admin/payroll/staff/*",
      "POST /admin/payroll/staff/*/salary", "GET /admin/payroll/staff/*/attendance", "POST /admin/payroll/staff/*/absences",
      "POST /admin/payroll/staff/*/present", "GET /admin/payroll/staff/*/export", "GET /admin/expenses/export"),
  // ---- stock
  INVENTORY("stock", true, null, "POST /admin/products", "PUT,PATCH /admin/products/*", "PUT /admin/products/*/pos", "POST /admin/products/*/variants",
      "POST /admin/products/*/stock", "POST /admin/products/*/image", "POST /admin/products/*/images/2", "DELETE /admin/products/*/images/*",
      "PUT /admin/product-groups/*", "GET /admin/products/*/purchase-prices", "GET /admin/products/export", "GET /pos/products"),
  PRODUCT_DELETE("stock", false, INVENTORY, "DELETE /admin/products/*"),
  STOCK("stock", true, null, "POST /admin/stock-takes", "GET /admin/stock-movements", "POST /admin/stock/lots/*/write-off", "PUT /admin/stock/lots/*/price",
      "POST /admin/stock/lots/*/remove", "PUT /admin/stock/lots/*/batch",
      "GET /admin/stock/low", "GET /admin/stock/expiring", "GET,PUT /admin/variants/*/lot-settings", "POST /admin/products/*/stock"),
  STOCK_REPORT("stock", false, STOCK, "GET /admin/stock/valuation/**", "GET /admin/stock/lot-check", "GET /admin/stock/defective/**",
      "POST /admin/stock/defective/*/resolve", "GET /admin/stock/low/export", "GET /admin/stock/expiring/export", "GET /admin/stock-movements/export",
      "GET /admin/reports/margin/**", "GET /admin/reports/expiry/**", "GET /admin/reports/destroyed/**"),
  LABELS("stock", true, null, "POST /admin/labels", "GET,PUT /admin/labels/**", "POST /admin/variants/*/barcode/generate", "GET /admin/label-templates",
      "GET /admin/label-templates/*"),
  LABEL_DESIGN("stock", false, LABELS, "POST /admin/label-templates/**", "PUT,DELETE /admin/label-templates/*"),
  CATEGORIES("stock", false, null, "POST /admin/categories/**", "PUT,DELETE /admin/categories/*", "POST /admin/units", "PUT,DELETE /admin/units/*"),
  GST_MASTER("stock", false, null, "GET,POST,PUT,DELETE /admin/gst-master/**"),
  // ---- money and reports
  BANK("reports", false, null, "GET,POST,PUT,DELETE /admin/money-accounts/**", "GET,POST /admin/settlements/**", "GET /admin/bank-reports/**",
      "GET /admin/payments/**", "GET /admin/payment-terminals", "GET /admin/reports/day-book/bank-statement/**"),
  REFUNDS("reports", false, null, "GET,POST /admin/refunds/**"),
  REPORTS("reports", false, null, "GET,POST /admin/reports/**", "GET /admin/reports/credit/**", "GET /admin/reports/margin/**", "GET /admin/reports/expiry/**",
      "GET /admin/reports/destroyed/**",
      "GET /admin/reports/day-book/bank-statement/**", "GET /admin/receipts/**", "GET /admin/pos/shifts/**"),
  // ---- messages
  PUSH("messages", false, null, "GET,POST,PUT,DELETE /admin/notifications/**"),
  WHATSAPP("messages", false, null, "GET,POST /admin/bill-messages/**", "GET,POST /admin/order-messages/**"),
  REFERRAL("messages", false, null, "GET,PUT /admin/referral/**");

  /** Every cashier may read these: names, prices and pick lists the pages above are built from. */
  private static final List<String> ALWAYS = List.of("GET /pos/shop", "GET /admin/parties/setup", "GET /admin/products", "GET /admin/products/*",
      "GET /admin/products/*/images", "GET /admin/products/*/variants", "GET /admin/products/*/pos", "GET /admin/variants/*/lots",
      "GET /admin/categories", "GET /admin/units");

  private record Rule(Set<String> methods, PathPattern path, StaffRight right) {}

  private static final List<Rule> RULES = rules();

  private final String group;
  private final boolean builtIn;
  private final StaffRight needs;
  private final String[] opens;

  StaffRight(String group, boolean builtIn, StaffRight needs, String... opens) {
    this.group = group;
    this.builtIn = builtIn;
    this.needs = needs;
    this.opens = opens;
  }

  /** Heading the right is listed under. */
  public String group() { return group; }

  /** True when a cashier has the right without the admin doing anything. */
  public boolean builtIn() { return builtIn; }

  /** The right this one builds on and is useless without, or null. */
  public StaffRight needs() { return needs; }

  /** The rights every new cashier starts with. */
  public static Set<StaffRight> builtInRights() {
    Set<StaffRight> out = EnumSet.noneOf(StaffRight.class);
    for (StaffRight r : values()) if (r.builtIn) out.add(r);
    return out;
  }

  /** {@code picked} without the rights whose base right is missing. */
  public static Set<StaffRight> effective(Collection<StaffRight> picked) {
    Set<StaffRight> out = EnumSet.noneOf(StaffRight.class);
    for (StaffRight r : picked) if (r.needs == null || picked.contains(r.needs)) out.add(r);
    return out;
  }

  /** Whether a cashier with {@code rights} may send this request; {@code uri} starts with {@code /api/v1}. */
  public static boolean allows(Collection<StaffRight> rights, String method, String uri) {
    PathContainer path = PathContainer.parsePath(uri);
    String m = "HEAD".equals(method) ? "GET" : method;
    List<Rule> best = new ArrayList<>();
    for (Rule r : RULES) {
      if (!r.methods.contains(m) || !r.path.matches(path)) continue;
      int c = best.isEmpty() ? 0 : PathPattern.SPECIFICITY_COMPARATOR.compare(r.path, best.getFirst().path);
      if (c < 0) best.clear();
      if (c <= 0) best.add(r);
    }
    return best.stream().anyMatch(r -> r.right == null || rights.contains(r.right));
  }

  private static List<Rule> rules() {
    List<Rule> out = new ArrayList<>();
    for (String s : ALWAYS) out.add(rule(s, null));
    for (StaffRight r : values()) for (String s : r.opens) out.add(rule(s, r));
    return List.copyOf(out);
  }

  private static Rule rule(String s, StaffRight right) {
    String[] p = s.split(" ");
    return new Rule(Set.copyOf(Arrays.asList(p[0].split(","))), PathPatternParser.defaultInstance.parse("/api/v1" + p[1]), right);
  }
}
