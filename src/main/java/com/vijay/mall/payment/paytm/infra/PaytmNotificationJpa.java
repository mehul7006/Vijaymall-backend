package com.vijay.mall.payment.paytm.infra;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

/** Spring Data access to {@code paytm_notification}. */
public interface PaytmNotificationJpa extends JpaRepository<PaytmNotificationEntity, UUID> {
  /** The notification with this event key (a repeated delivery). */
  Optional<PaytmNotificationEntity> findByEventKey(String eventKey);

  /** All, newest first. */
  Page<PaytmNotificationEntity> findAllByOrderByReceivedAtDesc(Pageable page);

  /** One kind, newest first. */
  Page<PaytmNotificationEntity> findByKindOrderByReceivedAtDesc(String kind, Pageable page);

  /** Verified or not, newest first. */
  Page<PaytmNotificationEntity> findByVerifiedOrderByReceivedAtDesc(boolean verified, Pageable page);

  /** One kind, verified or not, newest first. */
  Page<PaytmNotificationEntity> findByKindAndVerifiedOrderByReceivedAtDesc(String kind, boolean verified, Pageable page);
}
