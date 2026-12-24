package com.vijay.mall.identity.api;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.identity.infra.FavouriteMenuRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The favourite menu of the signed-in admin or cashier: the pages in their quick menu. Everyone has their own list, the same on every
 * counter. It only holds links; what a page may show is still decided by the page's own endpoints.
 */
@RestController
@RequestMapping("/api/v1/me/favourite-menu")
public class FavouriteMenuController {
  /** Most pages one person can pick. */
  public static final int MAX = 10;
  private static final Pattern TARGET = Pattern.compile("/admin[A-Za-z0-9/_?=&-]{0,90}");

  /** The picked pages, in the order shown; each one is a route of the app such as {@code /admin/pos}. */
  @Schema(name = "FavouriteMenu")
  public record FavouriteMenu(List<String> targets) {}

  private final FavouriteMenuRepository repo;
  private final Clock clock;

  /** Creates the controller. */
  public FavouriteMenuController(FavouriteMenuRepository repo, Clock clock) {
    this.repo = repo;
    this.clock = clock;
  }

  /** The caller's list; empty when nothing was picked yet. */
  @GetMapping
  public FavouriteMenu get() { return new FavouriteMenu(repo.find(CurrentUser.id())); }

  /** Replaces the caller's list. Answers 400 for more than {@value #MAX} pages, the same page twice or something that is not an admin page. */
  @PutMapping
  public FavouriteMenu save(@RequestBody FavouriteMenu body) {
    List<String> targets = body.targets();
    if (targets == null) throw ApiException.validation("targets", "is required");
    if (targets.size() > MAX) throw ApiException.validation("targets", "at most " + MAX + " pages");
    for (String t : targets) {
      if (t == null || !TARGET.matcher(t).matches()) throw ApiException.validation("targets", "not a page of the admin app");
    }
    if (new HashSet<>(targets).size() != targets.size()) throw ApiException.validation("targets", "the same page is in the list twice");
    repo.save(CurrentUser.id(), targets, clock.instant());
    return new FavouriteMenu(targets);
  }
}
