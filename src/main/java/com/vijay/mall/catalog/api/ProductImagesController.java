package com.vijay.mall.catalog.api;

import com.vijay.mall.catalog.app.ImageStore;
import com.vijay.mall.catalog.app.ProductImagesService;
import com.vijay.mall.catalog.app.ProductImagesService.Images;
import com.vijay.mall.common.error.ApiException;
import java.io.IOException;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * The pictures of a product (at most two). The main picture is uploaded with {@code POST /admin/products/{id}/image}; the second one
 * here. The shop reads both to let the customer swipe between them.
 */
@RestController
public class ProductImagesController {
  private final ProductImagesService service;
  private final ImageStore store;

  /** Creates the controller. */
  public ProductImagesController(ProductImagesService service, ImageStore store) {
    this.service = service;
    this.store = store;
  }

  /** Public: the pictures of a product in the shop, main first; 404 when it is not shown. */
  @GetMapping("/api/v1/products/{id}/images")
  public Images shop(@PathVariable UUID id) { return service.images(id, true); }

  /** Admin: the pictures of a product, main first. */
  @GetMapping("/api/v1/admin/products/{id}/images")
  public Images admin(@PathVariable UUID id) { return service.images(id, false); }

  /**
   * Admin: uploads the second picture (multipart field {@code file}) onto every pack of the product, replacing the earlier second
   * picture. With no main picture yet it becomes the main one.
   */
  @PostMapping("/api/v1/admin/products/{id}/images/2")
  public Images second(@PathVariable UUID id, @RequestParam("file") MultipartFile file) throws IOException {
    if (file.isEmpty()) throw ApiException.validation("file", "file is empty");
    service.images(id, false);
    return service.setSecond(id, store.save(file.getBytes(), "products"));
  }

  /** Admin: removes picture 1 (main; the second moves up) or 2. */
  @DeleteMapping("/api/v1/admin/products/{id}/images/{slot}")
  public Images remove(@PathVariable UUID id, @PathVariable int slot) { return service.remove(id, slot); }
}
