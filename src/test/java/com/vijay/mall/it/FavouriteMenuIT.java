package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import com.vijay.mall.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** Every staff member has their own favourite menu of at most ten pages; customers have none. */
@SuppressWarnings({"unchecked", "rawtypes"})
class FavouriteMenuIT extends IntegrationTestBase {
  private static final String URL = "/api/v1/me/favourite-menu";

  private HttpStatus save(String token, Object targets) {
    return HttpStatus.valueOf(call(HttpMethod.PUT, URL, token, Map.of("targets", targets), null).getStatusCode().value());
  }

  @Test void adminAndCashierEachKeepTheirOwnListInTheirOwnOrder() {
    String admin = adminToken();
    String cashier = token("cashier@vijaysupermall.local");
    assertThat(save(admin, List.of("/admin/reports", "/admin", "/admin/counter?tab=low"))).isEqualTo(HttpStatus.OK);
    assertThat(save(cashier, List.of("/admin/pos"))).isEqualTo(HttpStatus.OK);
    assertThat(get(URL, admin).getBody()).containsEntry("targets", List.of("/admin/reports", "/admin", "/admin/counter?tab=low"));
    assertThat(get(URL, cashier).getBody()).containsEntry("targets", List.of("/admin/pos"));

    assertThat(save(cashier, List.of())).isEqualTo(HttpStatus.OK);
    assertThat(get(URL, cashier).getBody()).containsEntry("targets", List.of());
  }

  @Test void refusesTooManyRepeatedOrForeignPagesAndKeepsTheOldList() {
    String admin = adminToken();
    List<String> ten = IntStream.range(0, 10).mapToObj(i -> "/admin/p" + i).toList();
    assertThat(save(admin, ten)).isEqualTo(HttpStatus.OK);
    assertThat(save(admin, IntStream.range(0, 11).mapToObj(i -> "/admin/p" + i).toList())).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(save(admin, List.of("/admin/pos", "/admin/pos"))).isEqualTo(HttpStatus.BAD_REQUEST);
    for (String bad : List.of("https://example.com", "/home", "/admin/a\n/admin/b", "")) assertThat(save(admin, List.of(bad))).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(URL, admin).getBody()).containsEntry("targets", ten);
  }

  @Test void customersAndGuestsAreRefused() {
    assertThat(get(URL, token("fav-" + UUID.randomUUID() + "@example.com")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(get(URL, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }
}
