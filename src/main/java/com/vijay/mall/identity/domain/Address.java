package com.vijay.mall.identity.domain;

import java.util.UUID;

/**
 * A saved delivery address of a customer.
 * @param id the address id; null before it is saved
 * @param label short name such as Home or Office
 * @param line1 house number and street; for an address saved in parts it is the house number and society joined
 * @param area locality or area
 * @param pincode postal code
 * @param isDefault true for the customer's default address (at most one per customer)
 * @param phone contact number for the delivery (10 digits), or null when none was given; old order snapshots have none
 * @param houseNo house or flat number, or null for an address saved before addresses had parts
 * @param society society, building or street name, or null
 * @param landmark a nearby landmark, or null
 * @param postOffice the post office, or null
 * @param city the city or village, or null
 */
public record Address(UUID id, String label, String line1, String area, String pincode, boolean isDefault, String phone,
                      String houseNo, String society, String landmark, String postOffice, String city) {
  /** An address without parts (house number, society, landmark, post office, city). */
  public Address(UUID id, String label, String line1, String area, String pincode, boolean isDefault, String phone) {
    this(id, label, line1, area, pincode, isDefault, phone, null, null, null, null, null);
  }

  /** An address without a contact phone or parts. */
  public Address(UUID id, String label, String line1, String area, String pincode, boolean isDefault) {
    this(id, label, line1, area, pincode, isDefault, null);
  }

  /** The same address with another id and default flag. */
  public Address with(UUID newId, boolean newDefault) {
    return new Address(newId, label, line1, area, pincode, newDefault, phone, houseNo, society, landmark, postOffice, city);
  }
}
