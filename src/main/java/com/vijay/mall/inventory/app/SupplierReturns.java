package com.vijay.mall.inventory.app;

import com.vijay.mall.inventory.infra.DefectiveRepository;
import java.util.UUID;

/** Sends damaged goods a customer brought back to the supplier they were bought from (done by purchasing). */
public interface SupplierReturns {
  /**
   * Makes the debit note(s) for a confirmed-defective batch, inside the caller's transaction.
   *
   * @return the debit note numbers; empty when no purchase bill is known for the goods
   */
  String sendDefective(UUID actor, DefectiveRepository.Row batch);
}
