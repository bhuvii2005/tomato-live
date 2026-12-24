package com.tomato.live.dispatch;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DispatchOfferRepository extends JpaRepository<DispatchOfferEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOfferEntity o WHERE o.id = :id")
    Optional<DispatchOfferEntity> findByIdForUpdate(@Param("id") UUID id);

    @Query("SELECT o FROM DispatchOfferEntity o WHERE o.riderId = :riderId AND o.status = 'PENDING' AND o.expiresAt > :now ORDER BY o.createdAt ASC")
    List<DispatchOfferEntity> findActivePendingOffersForRider(@Param("riderId") UUID riderId, @Param("now") Instant now);

    @Query("SELECT COUNT(o) FROM DispatchOfferEntity o WHERE o.riderId = :riderId AND o.status = 'PENDING' AND o.expiresAt > :now")
    long countActivePendingOffersForRider(@Param("riderId") UUID riderId, @Param("now") Instant now);

    @Query("SELECT o FROM DispatchOfferEntity o WHERE o.orderId = :orderId AND o.status = 'PENDING' AND o.expiresAt > :now")
    Optional<DispatchOfferEntity> findActivePendingOfferForOrder(@Param("orderId") UUID orderId, @Param("now") Instant now);

    List<DispatchOfferEntity> findByOrderIdOrderByCreatedAtAsc(UUID orderId);

    @Query("SELECT o.id FROM DispatchOfferEntity o WHERE o.status = 'PENDING' AND o.expiresAt <= :now")
    List<UUID> findExpiredPendingOfferIds(@Param("now") Instant now);
}
