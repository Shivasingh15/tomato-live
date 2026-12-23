package com.tomatolive.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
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

    List<OrderEntity> findByCustomerIdOrderByPlacedAtDesc(UUID customerId);

    List<OrderEntity> findByRestaurantIdOrderByPlacedAtDesc(UUID restaurantId);

    List<OrderEntity> findByAssignedRiderIdAndStatusIn(UUID riderId, Collection<OrderStatus> statuses);

    List<OrderEntity> findByAssignedRiderIdOrderByPlacedAtDesc(UUID riderId);

    long countByStatus(OrderStatus status);

    List<OrderEntity> findTop50ByOrderByPlacedAtDesc();

    @Modifying
    @Query("UPDATE OrderEntity o SET o.delayReason = :delayReason WHERE o.id = :id")
    void updateDelayReason(@Param("id") UUID id, @Param("delayReason") String delayReason);
}
