package com.vijay.mall.pos.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.pos.domain.PosRecords.SaleRecord;
import com.vijay.mall.pos.domain.PosRecords.ShopSetting;
import com.vijay.mall.pos.infra.BillMessageRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BillWhatsAppServiceTest {
  private static final Instant NOW = Instant.parse("2026-11-21T10:00:00Z");
  private final BillMessageRepository repo = mock(BillMessageRepository.class);
  private final WhatsAppSender sender = mock(WhatsAppSender.class);
  private final RuntimeSettings settings = mock(RuntimeSettings.class);
  private final PosService pos = mock(PosService.class);
  private final ShopService shop = mock(ShopService.class);
  private BillWhatsAppService service;

  @BeforeEach
  void setUp() {
    service = new BillWhatsAppService(repo, sender, settings, pos, shop, mock(AuditService.class), Clock.fixed(NOW, ZoneOffset.UTC));
    when(settings.getBool(Settings.WHATSAPP_ENABLED)).thenReturn(true);
    when(settings.getBool(Settings.WHATSAPP_BILLS_ENABLED)).thenReturn(true);
    when(settings.getBool(Settings.WHATSAPP_BILL_LINK)).thenReturn(true);
    when(settings.get(Settings.WHATSAPP_PUBLIC_BASE_URL)).thenReturn("https://shop.example/");
  }

  private SaleRecord sale(String mobile) {
    SaleRecord s = mock(SaleRecord.class);
    when(s.id()).thenReturn(UUID.fromString("00000000-0000-0000-0000-000000000001"));
    when(s.customerMobile()).thenReturn(mobile);
    when(s.invoiceNo()).thenReturn("VSM/26-27/000042");
    when(s.totalPaise()).thenReturn(25_005L);
    return s;
  }

  @Test
  void nothingIsQueuedWhenTheAdminSwitchedItOff() {
    when(settings.getBool(Settings.WHATSAPP_BILLS_ENABLED)).thenReturn(false);
    service.onSale(sale("9876543210"));
    verify(repo, never()).insertIfAbsent(any(), any(), anyString(), anyString(), any());
  }

  @Test
  void nothingIsQueuedForABillWithoutAMobileNumber() {
    service.onSale(sale(null));
    service.onSale(sale(" "));
    verify(repo, never()).insertIfAbsent(any(), any(), anyString(), anyString(), any());
  }

  @Test
  void aBillWithAMobileNumberIsQueued() {
    SaleRecord s = sale("9876543210");
    UUID id = s.id();
    service.onSale(s);
    verify(repo).insertIfAbsent(any(), eq(id), anyString(), eq("9876543210"), eq(NOW));
  }

  @Test
  void aQueueingProblemNeverBreaksTheBill() {
    when(repo.insertIfAbsent(any(), any(), anyString(), anyString(), any())).thenThrow(new IllegalStateException("db down"));
    service.onSale(sale("9876543210"));
  }

  @Test
  void manualSendIsRefusedWhenSwitchedOff() {
    when(settings.getBool(Settings.WHATSAPP_BILLS_ENABLED)).thenReturn(false);
    assertThatThrownBy(() -> service.send(UUID.randomUUID(), UUID.randomUUID(), "9876543210", false)).isInstanceOf(ApiException.class);
  }

  @Test
  void manualSendRejectsABadNumber() {
    SaleRecord s = sale(null);
    when(pos.get(s.id())).thenReturn(s);
    assertThatThrownBy(() -> service.send(UUID.randomUUID(), s.id(), "12345", false)).isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> service.send(UUID.randomUUID(), s.id(), null, false)).isInstanceOf(ApiException.class);
  }

  @Test
  void amountIsShownInRupeesAndPaise() {
    assertThat(BillWhatsAppService.amount(25_005)).isEqualTo("Rs 250.05");
    assertThat(BillWhatsAppService.amount(500)).isEqualTo("Rs 5.00");
  }

  @Test
  void publicBillIsFoundOnlyForAKnownLongToken() {
    assertThat(service.publicBill("short")).isEmpty();
    when(repo.findByToken("x".repeat(32))).thenReturn(Optional.empty());
    assertThat(service.publicBill("x".repeat(32))).isEmpty();
  }

  @Test
  void statusIsNoneForABillNeverQueued() {
    when(repo.findBySale(any())).thenReturn(Optional.empty());
    BillWhatsAppService.Status st = service.status(UUID.randomUUID());
    assertThat(st.status()).isEqualTo("NONE");
    assertThat(st.enabled()).isTrue();
  }

  @Test
  void deliverDueDoesNothingWhenSwitchedOff() {
    when(settings.getBool(Settings.WHATSAPP_BILLS_ENABLED)).thenReturn(false);
    service.deliverDue();
    when(settings.getBool(Settings.WHATSAPP_BILLS_ENABLED)).thenReturn(true);
    when(settings.getBool(Settings.WHATSAPP_ENABLED)).thenReturn(false);
    service.deliverDue();
    verify(repo, never()).claimDue(any(), any(), anyInt(), any());
  }

  @Test
  void withTheLinkSwitchedOffTheBillGoesOutWithoutOne() throws Exception {
    SaleRecord s = sale("9876543210");
    UUID saleId = s.id();
    when(settings.getBool(Settings.WHATSAPP_BILL_LINK)).thenReturn(false);
    when(settings.get(Settings.WHATSAPP_PUBLIC_BASE_URL)).thenReturn("");
    when(pos.get(saleId)).thenReturn(s);
    ShopSetting info = mock(ShopSetting.class);
    when(info.shopName()).thenReturn("Vijay");
    when(shop.get()).thenReturn(info);
    var m = new BillMessageRepository.Message(UUID.randomUUID(), saleId, "t", "9876543210", "PENDING", 0, null, null, NOW, null, NOW);
    when(repo.claimDue(eq(NOW), any(), eq(20), eq(null))).thenReturn(List.of(m));
    when(sender.sendBill("9876543210", "Vijay", "VSM/26-27/000042", "Rs 250.05", null)).thenReturn("wamid.1");
    service.deliverDue();
    verify(repo).markSent(m.id(), "wamid.1", NOW);
  }
}
