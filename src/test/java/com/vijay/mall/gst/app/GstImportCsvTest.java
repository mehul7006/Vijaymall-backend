package com.vijay.mall.gst.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.pos.infra.WhatsAppConnectionTester;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reading the master CSV (quotes, doubled quotes, CRLF) and the WhatsApp public-address check. */
class GstImportCsvTest {
  @Test
  void quotedFieldsWithCommasQuotesAndLineEndsAreRead() {
    List<List<String>> rows = GstImportService.parseCsv("a,b,c\r\n1,\"Chicken, fresh\",\"say \"\"hi\"\"\"\n2,,\"two\nlines\"");
    assertThat(rows).hasSize(3);
    assertThat(rows.get(1)).containsExactly("1", "Chicken, fresh", "say \"hi\"");
    assertThat(rows.get(2)).containsExactly("2", "", "two\nlines");
  }

  @Test
  void onlyAnAddressCustomersCanOpenPasses() {
    assertThat(WhatsAppConnectionTester.reachability("")).contains("empty");
    assertThat(WhatsAppConnectionTester.reachability("http://shop.example.in")).contains("https");
    assertThat(WhatsAppConnectionTester.reachability("https://localhost:8090")).contains("only works inside the shop");
    assertThat(WhatsAppConnectionTester.reachability("https://192.168.1.5")).contains("only works inside the shop");
    assertThat(WhatsAppConnectionTester.reachability("https://172.20.0.3")).contains("only works inside the shop");
    assertThat(WhatsAppConnectionTester.reachability("https://api.vijaysupermall.in")).isNull();
  }
}
