package com.tomato.live.orders;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<OrderEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OrderEntity o WHERE o.id = :id")
    Optional<OrderEntity> findByIdForUpdate(@Param("id") UUID id);

    Optional<OrderEntity> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    Optional<OrderEntity> findTopByCustomerIdOrderByPlacedAtDesc(UUID customerId);

    List<OrderEntity> findByRiderIdAndStatusIn(UUID riderId, Collection<OrderStatus> statuses);

    List<OrderEntity> findByRiderIdInAndStatus(Collection<UUID> riderIds, OrderStatus status);

    List<OrderEntity> findTop5ByStatusAndRiderIdIsNullOrderByReadyAtAsc(OrderStatus status);

    @Query("SELECT o FROM OrderEntity o WHERE o.status = 'READY' AND o.riderId IS NULL ORDER BY o.readyAt ASC")
    List<OrderEntity> findReadyUnassignedOrders();
}
