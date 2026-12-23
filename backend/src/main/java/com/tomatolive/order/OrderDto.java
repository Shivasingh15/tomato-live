package com.tomatolive.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record OrderDto(
        UUID id,
        OrderStatus status,
        BigDecimal total,
        PaymentStatus paymentStatus,
        UUID customerId,
        UUID restaurantId,
        UUID assignedRiderId,
        double pickupLat,
        double pickupLng,
        double dropoffLat,
        double dropoffLng,
        String itemsJson,
        String delayReason,
        BigDecimal surgeMultiplier,
        Integer etaSeconds,
        Instant placedAt,
        Instant acceptedAt,
        Instant readyAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        Instant cancelledAt
) {
    public static OrderDto from(OrderEntity e, Integer etaSeconds) {
        return new OrderDto(
                e.getId(),
                e.getStatus(),
                e.getTotal(),
                e.getPaymentStatus(),
                e.getCustomerId(),
                e.getRestaurantId(),
                e.getAssignedRiderId(),
                e.getPickupLat(),
                e.getPickupLng(),
                e.getDropoffLat(),
                e.getDropoffLng(),
                e.getItemsJson(),
                e.getDelayReason(),
                e.getSurgeMultiplier(),
                etaSeconds,
                e.getPlacedAt(),
                e.getAcceptedAt(),
                e.getReadyAt(),
                e.getPickedUpAt(),
                e.getDeliveredAt(),
                e.getCancelledAt()
        );
    }
}
