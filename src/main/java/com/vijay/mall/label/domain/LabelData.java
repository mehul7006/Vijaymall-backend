package com.vijay.mall.label.domain;

import java.time.LocalDate;

/**
 * Everything one label can print for one variant. Blank or null values are left off the label.
 *
 * @param shopName the shop name
 * @param nameEn display name in English (name, variant and pack size)
 * @param nameGu product name in Gujarati; blank when there is none
 * @param packSize pack size text
 * @param mrpPaise maximum retail price in paise
 * @param pricePaise selling price in paise
 * @param pricePerUnit text such as {@code Rs 118.00/kg}; null when the pack size could not be read
 * @param packedOn packing date, or null
 * @param bestBefore best-before date, or null
 * @param batchNo batch number, or blank
 * @param barcodePayload the digits or text the barcode encodes
 * @param repackedBy who packed it, for example {@code VIJAY SUPER MALL, ODHAV}; blank leaves the line off
 * @param mobile the shop's mobile number, or blank
 * @param fssai the FSSAI licence number, or blank
 * @param foodMark {@code VEG}, {@code NON_VEG} or null
 * @param logo the shop logo picture (PNG or JPEG), or null
 */
public record LabelData(String shopName, String nameEn, String nameGu, String packSize, long mrpPaise, long pricePaise,
                        String pricePerUnit, LocalDate packedOn, LocalDate bestBefore, String batchNo, String barcodePayload,
                        String repackedBy, String mobile, String fssai, String foodMark, byte[] logo) {
  /** The same label with another barcode. */
  public LabelData withBarcode(String code) {
    return new LabelData(shopName, nameEn, nameGu, packSize, mrpPaise, pricePaise, pricePerUnit, packedOn, bestBefore, batchNo, code,
        repackedBy, mobile, fssai, foodMark, logo);
  }

  /** A label without the shop details. */
  public LabelData(String shopName, String nameEn, String nameGu, String packSize, long mrpPaise, long pricePaise, String pricePerUnit,
                   LocalDate packedOn, LocalDate bestBefore, String batchNo, String barcodePayload) {
    this(shopName, nameEn, nameGu, packSize, mrpPaise, pricePaise, pricePerUnit, packedOn, bestBefore, batchNo, barcodePayload, "", "", "", null, null);
  }
}
