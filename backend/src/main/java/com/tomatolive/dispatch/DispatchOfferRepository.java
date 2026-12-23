package com.tomatolive.dispatch;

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

    List<DispatchOfferEntity> findByRiderIdAndStatusAndExpiresAtAfter(UUID riderId, OfferStatus status, Instant now);

    List<DispatchOfferEntity> findByOrderIdOrderByCreatedAtAsc(UUID orderId);

    Optional<DispatchOfferEntity> findByOrderIdAndStatus(UUID orderId, OfferStatus status);

    boolean existsByOrderIdAndStatus(UUID orderId, OfferStatus status);

    long countByRiderIdAndStatusAndExpiresAtAfter(UUID riderId, OfferStatus status, Instant now);

    List<DispatchOfferEntity> findByStatusAndExpiresAtBefore(OfferStatus status, Instant now);

    int countByOrderId(UUID orderId);
}
