package com.tomatolive.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.AppException;
import com.tomatolive.dispatch.DispatchOfferEntity;
import com.tomatolive.dispatch.DispatchOfferRepository;
import com.tomatolive.dispatch.OfferStatus;
import com.tomatolive.rider.RiderEntity;
import com.tomatolive.rider.RiderRepository;
import com.tomatolive.tracking.TrackingPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;

@Service
public class OrderService {

    public static final String DISPATCH_STREAM = "dispatch:orders";

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final OrderEventRepository orderEventRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final StringRedisTemplate redisTemplate;
    private final TrackingPublisher trackingPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public OrderService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            OrderEventRepository orderEventRepository,
            RiderRepository riderRepository,
            DispatchOfferRepository dispatchOfferRepository,
            StringRedisTemplate redisTemplate,
            TrackingPublisher trackingPublisher,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.orderEventRepository = orderEventRepository;
        this.riderRepository = riderRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.redisTemplate = redisTemplate;
        this.trackingPublisher = trackingPublisher;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    public record CreateOrderResult(OrderDto order, boolean replayed) {}

    public CreateOrderResult createOrder(
            UUID customerId,
            String idempotencyKey,
            UUID restaurantId,
            BigDecimal total,
            Object items,
            Double dropoffLat,
            Double dropoffLng) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new AppException(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }

        try {
            return transactionTemplate.execute(status -> createOrderTx(
                    customerId, idempotencyKey, restaurantId, total, items, dropoffLat, dropoffLng
            ));
        } catch (DataIntegrityViolationException concurrentDup) {
            OrderEntity winner = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, idempotencyKey)
                    .orElseThrow(() -> concurrentDup);
            return new CreateOrderResult(toDtoWithEta(winner), true);
        }
    }

    private CreateOrderResult createOrderTx(
            UUID customerId,
            String idempotencyKey,
            UUID restaurantId,
            BigDecimal total,
            Object items,
            Double dropoffLat,
            Double dropoffLng) {
        Optional<OrderEntity> existing = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, idempotencyKey);
        if (existing.isPresent()) {
            return new CreateOrderResult(toDtoWithEta(existing.get()), true);
        }

        RestaurantEntity restaurant = restaurantRepository.findById(restaurantId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));

        if (total == null || total.compareTo(BigDecimal.ZERO) < 0) {
            throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_TOTAL", "Order total must be non-negative");
        }

        String itemsJson;
        try {
            itemsJson = objectMapper.writeValueAsString(items == null ? List.of() : items);
        } catch (Exception e) {
            itemsJson = "[]";
        }

        double dLat = dropoffLat != null ? dropoffLat : restaurant.getLat() + 0.012;
        double dLng = dropoffLng != null ? dropoffLng : restaurant.getLng() + 0.012;

        OrderEntity order = new OrderEntity();
        order.setId(UUID.randomUUID());
        order.setCustomerId(customerId);
        order.setRestaurantId(restaurant.getId());
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setTotal(total.setScale(2, RoundingMode.HALF_UP));
        order.setItemsJson(itemsJson);
        order.setPickupLat(restaurant.getLat());
        order.setPickupLng(restaurant.getLng());
        order.setDropoffLat(dLat);
        order.setDropoffLng(dLng);
        order.setIdempotencyKey(idempotencyKey);
        order.setSurgeMultiplier(computeZoneSurge(restaurant.getZoneId()));
        order.setPlacedAt(Instant.now());
        order.setUpdatedAt(Instant.now());

        orderRepository.saveAndFlush(order);
        recordEvent(order.getId(), "ORDER_PLACED", Map.of("total", order.getTotal(), "surge", order.getSurgeMultiplier()));

        return new CreateOrderResult(toDtoWithEta(order), false);
    }

    @Transactional(readOnly = true)
    public OrderDto getOrder(UUID orderId, JwtPrincipal actor) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        if (actor != null && actor.role() != UserRole.ADMIN) {
            boolean allowed = switch (actor.role()) {
                case CUSTOMER -> order.getCustomerId().equals(actor.userId());
                case RESTAURANT -> restaurantRepository.findById(order.getRestaurantId())
                        .map(r -> r.getOwnerUserId().equals(actor.userId()))
                        .orElse(false);
                case RIDER -> riderRepository.findByUserId(actor.userId())
                        .map(r -> Objects.equals(r.getId(), order.getAssignedRiderId())
                                || dispatchOfferRepository.findByRiderIdAndStatusAndExpiresAtAfter(r.getId(), OfferStatus.PENDING, Instant.now())
                                        .stream().anyMatch(o -> o.getOrderId().equals(orderId)))
                        .orElse(false);
                case ADMIN -> true;
            };
            if (!allowed) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have access to this order");
            }
        }
        return toDtoWithEta(order);
    }

    @Transactional(readOnly = true)
    public OrderDto getOrder(UUID orderId) {
        return getOrder(orderId, null);
    }

    @Transactional(readOnly = true)
    public List<OrderDto> listOrdersForPrincipal(JwtPrincipal principal) {
        List<OrderEntity> orders = switch (principal.role()) {
            case CUSTOMER -> orderRepository.findByCustomerIdOrderByPlacedAtDesc(principal.userId());
            case RESTAURANT -> restaurantRepository.findByOwnerUserId(principal.userId())
                    .map(r -> orderRepository.findByRestaurantIdOrderByPlacedAtDesc(r.getId()))
                    .orElse(List.of());
            case RIDER -> riderRepository.findByUserId(principal.userId())
                    .map(r -> orderRepository.findByAssignedRiderIdOrderByPlacedAtDesc(r.getId()))
                    .orElse(List.of());
            case ADMIN -> orderRepository.findTop50ByOrderByPlacedAtDesc();
        };
        return orders.stream().map(this::toDtoWithEta).toList();
    }

    @Transactional
    public OrderDto transitionStatus(UUID orderId, OrderStatus targetStatus, JwtPrincipal actor, String reason) {
        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        OrderStatus current = order.getStatus();
        validateActorPermission(order, targetStatus, actor);
        if (current == targetStatus) {
            return toDtoWithEta(order);
        }

        validateTransition(order, current, targetStatus, actor);

        Instant now = Instant.now();
        switch (targetStatus) {
            case ACCEPTED -> {
                if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                    throw new AppException(HttpStatus.CONFLICT, "PAYMENT_REQUIRED", "Order cannot be accepted before payment succeeds");
                }
                order.setAcceptedAt(now);
            }
            case READY -> {
                order.setReadyAt(now);
                if (order.getAcceptedAt() == null) {
                    order.setAcceptedAt(now);
                }
            }
            case PICKED_UP -> {
                if (order.getAssignedRiderId() == null) {
                    throw new AppException(HttpStatus.CONFLICT, "RIDER_NOT_ASSIGNED", "Cannot pick up order without an assigned rider");
                }
                order.setPickedUpAt(now);
            }
            case DELIVERED -> {
                order.setDeliveredAt(now);
                releaseRiderCapacity(order.getAssignedRiderId());
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setDelayReason(reason != null && !reason.isBlank() ? reason : "CANCELLED_BY_" + actor.role().name());
                cancelActiveOffersAndReleaseRider(order);
            }
            default -> throw new AppException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION",
                    "Cannot transition from " + current + " to " + targetStatus);
        }

        order.setStatus(targetStatus);
        order.setUpdatedAt(now);
        orderRepository.save(order);
        recordEvent(order.getId(), "STATUS_CHANGED", Map.of("from", current.name(), "to", targetStatus.name(), "actorRole", actor.role().name()));

        boolean enqueueDispatch = (targetStatus == OrderStatus.READY);
        afterCommit(() -> {
            trackingPublisher.publishOrderStatus(order);
            if (enqueueDispatch) {
                enqueueOrderForDispatch(order.getId());
            }
        });

        return toDtoWithEta(order);
    }

    public void enqueueOrderForDispatch(UUID orderId) {
        try {
            RecordId recordId = redisTemplate.opsForStream().add(
                    StreamRecords.string(Map.of(
                            "orderId", orderId.toString(),
                            "enqueuedAt", String.valueOf(System.currentTimeMillis())
                    )).withStreamKey(DISPATCH_STREAM)
            );
            if (recordId == null) {
                throw new IllegalStateException("Failed to enqueue dispatch stream record");
            }
        } catch (Exception ignored) {
        }
    }

    public void recordEvent(UUID orderId, String eventType, Map<String, Object> details) {
        OrderEventEntity ev = new OrderEventEntity();
        ev.setOrderId(orderId);
        ev.setEventType(eventType);
        try {
            ev.setDetails(objectMapper.writeValueAsString(details == null ? Map.of() : details));
        } catch (Exception e) {
            ev.setDetails("{}");
        }
        orderEventRepository.save(ev);
    }

    public OrderDto toDtoWithEta(OrderEntity order) {
        Integer eta = null;
        if (order.getAssignedRiderId() != null &&
                (order.getStatus() == OrderStatus.READY || order.getStatus() == OrderStatus.PICKED_UP)) {
            RiderEntity rider = riderRepository.findById(order.getAssignedRiderId()).orElse(null);
            if (rider != null && rider.getCurrentLat() != null && rider.getCurrentLng() != null) {
                eta = trackingPublisher.computeEta(order, rider.getCurrentLat(), rider.getCurrentLng(), rider.getAvgSpeedKmh()).etaSeconds();
            }
        }
        return OrderDto.from(order, eta);
    }

    private void validateActorPermission(OrderEntity order, OrderStatus target, JwtPrincipal actor) {
        UserRole role = actor.role();
        if (role == UserRole.ADMIN) {
            return;
        }
        if (role == UserRole.CUSTOMER) {
            if (!order.getCustomerId().equals(actor.userId())) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot modify another customer's order");
            }
            if (target != OrderStatus.CANCELLED) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Customers can only cancel orders");
            }
            return;
        }
        if (role == UserRole.RESTAURANT) {
            RestaurantEntity rest = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
            if (rest == null || !rest.getOwnerUserId().equals(actor.userId())) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot modify another restaurant's order");
            }
            if (target != OrderStatus.ACCEPTED && target != OrderStatus.READY && target != OrderStatus.CANCELLED) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Restaurant cannot mark order " + target);
            }
            return;
        }
        if (role == UserRole.RIDER) {
            if (target == OrderStatus.CANCELLED || target == OrderStatus.ACCEPTED || target == OrderStatus.READY) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Riders cannot mark order " + target);
            }
            RiderEntity rider = riderRepository.findByUserId(actor.userId()).orElse(null);
            if (rider == null || !Objects.equals(rider.getId(), order.getAssignedRiderId())) {
                throw new AppException(HttpStatus.FORBIDDEN, "NOT_ASSIGNED_RIDER", "Only the assigned rider can update delivery status");
            }
        }
    }

    private void validateTransition(OrderEntity order, OrderStatus current, OrderStatus target, JwtPrincipal actor) {
        boolean legal = switch (current) {
            case PLACED -> target == OrderStatus.ACCEPTED || target == OrderStatus.CANCELLED;
            case ACCEPTED -> target == OrderStatus.READY || target == OrderStatus.CANCELLED;
            case READY -> target == OrderStatus.PICKED_UP || target == OrderStatus.CANCELLED;
            case PICKED_UP -> target == OrderStatus.DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };

        if (!legal) {
            throw new AppException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION",
                    "Cannot transition order from " + current + " to " + target);
        }

        UserRole role = actor.role();
        if (role == UserRole.ADMIN) {
            return;
        }
        if (role == UserRole.CUSTOMER) {
            if (!order.getCustomerId().equals(actor.userId())) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot modify another customer's order");
            }
            if (target != OrderStatus.CANCELLED) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Customers can only cancel orders");
            }
            return;
        }
        if (role == UserRole.RESTAURANT) {
            RestaurantEntity rest = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
            if (rest == null || !rest.getOwnerUserId().equals(actor.userId())) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot modify another restaurant's order");
            }
            if (target != OrderStatus.ACCEPTED && target != OrderStatus.READY && target != OrderStatus.CANCELLED) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Restaurant cannot mark order " + target);
            }
            return;
        }
        if (role == UserRole.RIDER && target == OrderStatus.CANCELLED) {
            throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Riders cannot cancel orders");
        }
        if ((target == OrderStatus.ACCEPTED || target == OrderStatus.READY)) {
            throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Only restaurant or admin can mark order " + target);
        }
        if ((target == OrderStatus.PICKED_UP || target == OrderStatus.DELIVERED)) {
            if (role != UserRole.RIDER) {
                throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "Only rider or admin can mark order " + target);
            }
            RiderEntity rider = riderRepository.findByUserId(actor.userId()).orElse(null);
            if (rider == null || !Objects.equals(rider.getId(), order.getAssignedRiderId())) {
                throw new AppException(HttpStatus.FORBIDDEN, "NOT_ASSIGNED_RIDER", "Only the assigned rider can update delivery status");
            }
        }
    }

    private void releaseRiderCapacity(UUID riderId) {
        if (riderId == null) return;
        riderRepository.findByIdForUpdate(riderId).ifPresent(rider -> {
            if (rider.getActiveOrders() > 0) {
                rider.setActiveOrders(rider.getActiveOrders() - 1);
                riderRepository.save(rider);
            }
        });
    }

    private void cancelActiveOffersAndReleaseRider(OrderEntity order) {
        dispatchOfferRepository.findByOrderIdAndStatus(order.getId(), OfferStatus.PENDING).ifPresent(offer -> {
            offer.setStatus(OfferStatus.CANCELLED);
            offer.setRespondedAt(Instant.now());
            dispatchOfferRepository.save(offer);
        });
        dispatchOfferRepository.findByOrderIdAndStatus(order.getId(), OfferStatus.ACCEPTED).ifPresent(offer -> {
            offer.setStatus(OfferStatus.CANCELLED);
            dispatchOfferRepository.save(offer);
        });
        releaseRiderCapacity(order.getAssignedRiderId());
    }

    private BigDecimal computeZoneSurge(String zoneId) {
        try {
            long readyCount = orderRepository.countByStatus(OrderStatus.READY);
            long onlineRiders = Math.max(1L, riderRepository.countByOnlineTrue());
            double ratio = (double) readyCount / onlineRiders;
            if (ratio >= 2.0) return new BigDecimal("1.50");
            if (ratio >= 1.2) return new BigDecimal("1.25");
        } catch (Exception ignored) {
        }
        return BigDecimal.ONE;
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
