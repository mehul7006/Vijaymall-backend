package com.vijay.mall.report.api;

import com.vijay.mall.report.app.SalesRegisterService;
import com.vijay.mall.report.app.SalesRegisterService.BillDetail;
import com.vijay.mall.report.app.SalesRegisterService.ItemBills;
import com.vijay.mall.report.app.SalesRegisterService.ItemReport;
import com.vijay.mall.report.app.SalesRegisterService.Register;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin only (everything under /admin): the sales register (bill by bill, with cost, payments and profit) and the same sales product
 * by product. {@code from} and {@code to} are days in India time, both included (default today; at most 366 days); {@code source} is
 * ALL (default), POS (counter bills) or ONLINE (app orders).
 */
@RestController
@RequestMapping("/api/v1/admin/reports")
public class SalesRegisterController {
  private final SalesRegisterService register;

  /** Creates the controller. */
  public SalesRegisterController(SalesRegisterService register) { this.register = register; }

  /** Bills newest first, a page at a time, with totals (and received by payment mode) of the whole range. */
  @GetMapping("/sales-register")
  public Register bills(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                       @RequestParam(defaultValue = "ALL") String source, @RequestParam(defaultValue = "0") int page,
                       @RequestParam(defaultValue = "100") int size) {
    return register.register(from, to, source, page, size);
  }

  /** One bill item by item ({@code source} POS or ONLINE). */
  @GetMapping("/sales-register/{source}/{id}")
  public BillDetail bill(@PathVariable String source, @PathVariable UUID id) { return register.bill(source, id); }

  /** Products sold in the range with quantity, sale value, cost and profit, grouped by category. */
  @GetMapping("/item-sales")
  public ItemReport items(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                          @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                          @RequestParam(defaultValue = "ALL") String source) {
    return register.items(from, to, source);
  }

  /** The bills one product was sold on in the range. */
  @GetMapping("/item-sales/{productId}")
  public ItemBills itemBills(@PathVariable UUID productId,
                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                             @RequestParam(defaultValue = "ALL") String source) {
    return register.itemBills(productId, from, to, source);
  }
}
