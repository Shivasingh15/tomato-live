package com.tomatolive.dispatch;

import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.AppException;
import com.tomatolive.common.GeoUtils;
import com.tomatolive.order.OrderEntity;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderService;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.rider.RiderEntity;
import com.tomatolive.rider.RiderLocationService;
import com.tomatolive.rider.RiderRepository;
import com.tomatolive.tracking.TrackingPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class DispatchService {

    public static final String OFFER_EXPIRATIONS_ZSET = "offer:expirations";
    public static final String DISPATCH_RETRY_ZSET = "dispatch:retry";
    public static final String EXCLUDED_PREFIX = "dispatch:excluded:";
    private static final double[] SEARCH_RADII_KM = {3.0, 6.0, 12.0, 25.0};
    private static final double BATCH_DETOUR_METERS = 1500.0;

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderService orderService;
    private final StringRedisTemplate redisTemplate;
    private final TrackingPublisher trackingPublisher;
    private final long offerTimeoutSeconds;

    public DispatchService(
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            DispatchOfferRepository offerRepository,
            OrderService orderService,
            StringRedisTemplate redisTemplate,
            TrackingPublisher trackingPublisher,
            @Value("${app.dispatch.offer-timeout-seconds:30}") long offerTimeoutSeconds) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.orderService = orderService;
        this.redisTemplate = redisTemplate;
        this.trackingPublisher = trackingPublisher;
        this.offerTimeoutSeconds = offerTimeoutSeconds;
    }

    @Transactional
    public void dispatchOrder(UUID orderId) {
        OrderEntity order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getAssignedRiderId() != null) {
            return;
        }
        if (offerRepository.existsByOrderIdAndStatus(orderId, OfferStatus.PENDING)) {
            return;
        }

        Set<String> excluded = getExcludedRiders(orderId);
        CandidateMatch match = findBestCandidate(order, excluded);

        if (match == null) {
            order.setDelayReason("NO_RIDER_AVAILABLE");
            order.setUpdatedAt(Instant.now());
            orderRepository.save(order);
            orderService.recordEvent(orderId, "NO_RIDER_AVAILABLE", Map.of("excludedCount", excluded.size()));
            scheduleRetry(orderId, 5_000);
            return;
        }

        // Lock chosen rider and re-verify capacity including pending offer reservations
        RiderEntity lockedRider = riderRepository.findByIdForUpdate(match.rider().getId()).orElse(null);
        Instant now = Instant.now();
        long pendingOffers = lockedRider == null ? 0 :
                offerRepository.countByRiderIdAndStatusAndExpiresAtAfter(lockedRider.getId(), OfferStatus.PENDING, now);
        if (lockedRider == null || !lockedRider.isOnline()
                || (lockedRider.getActiveOrders() + pendingOffers) >= lockedRider.getCapacity()) {
            scheduleRetry(orderId, 1_500);
            return;
        }

        int attempt = offerRepository.countByOrderId(orderId) + 1;
        Instant expiresAt = now.plusSeconds(offerTimeoutSeconds);

        DispatchOfferEntity offer = new DispatchOfferEntity();
        offer.setId(UUID.randomUUID());
        offer.setOrderId(orderId);
        offer.setRiderId(lockedRider.getId());
        offer.setStatus(OfferStatus.PENDING);
        offer.setAttemptNumber(attempt);
        offer.setBatched(match.batched());
        offer.setCreatedAt(now);
        offer.setExpiresAt(expiresAt);
        offerRepository.save(offer);

        orderService.recordEvent(orderId, "OFFER_SENT", Map.of(
                "offerId", offer.getId().toString(),
                "riderId", lockedRider.getId().toString(),
                "attempt", attempt,
                "batched", match.batched(),
                "surgeMultiplier", order.getSurgeMultiplier()
        ));

        afterCommit(() -> {
            try {
                redisTemplate.opsForZSet().add(OFFER_EXPIRATIONS_ZSET, offer.getId().toString(), expiresAt.toEpochMilli());
            } catch (Exception ignored) {
            }
        });
    }

    @Transactional
    public Map<String, Object> acceptOffer(UUID riderId, UUID offerId, JwtPrincipal actor) {
        DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Dispatch offer not found"));

        if (!offer.getRiderId().equals(riderId)) {
            throw new AppException(HttpStatus.FORBIDDEN, "OFFER_NOT_FOR_RIDER", "Offer belongs to another rider");
        }

        Instant now = Instant.now();
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new AppException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING", "Offer is already " + offer.getStatus());
        }
        if (now.isAfter(offer.getExpiresAt())) {
            offer.setStatus(OfferStatus.EXPIRED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            throw new AppException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer has expired after " + offerTimeoutSeconds + " seconds");
        }

        OrderEntity order = orderRepository.findByIdForUpdate(offer.getOrderId())
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (order.getStatus() != OrderStatus.READY || order.getAssignedRiderId() != null) {
            throw new AppException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order is no longer available for assignment");
        }

        RiderEntity rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));

        if (actor != null && actor.role() == UserRole.RIDER && !rider.getUserId().equals(actor.userId())) {
            throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot accept offer for another rider");
        }
        if (!rider.isOnline()) {
            throw new AppException(HttpStatus.CONFLICT, "RIDER_OFFLINE", "Rider is currently offline");
        }
        if (rider.getActiveOrders() >= rider.getCapacity()) {
            throw new AppException(HttpStatus.CONFLICT, "RIDER_CAPACITY_EXCEEDED", "Rider has reached max capacity (" + rider.getCapacity() + ")");
        }

        offer.setStatus(OfferStatus.ACCEPTED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);

        order.setAssignedRiderId(riderId);
        if ("NO_RIDER_AVAILABLE".equals(order.getDelayReason())) {
            order.setDelayReason(null);
        }
        order.setUpdatedAt(now);
        orderRepository.save(order);

        rider.setActiveOrders(rider.getActiveOrders() + 1);
        riderRepository.save(rider);

        orderService.recordEvent(order.getId(), "RIDER_ASSIGNED", Map.of(
                "riderId", riderId.toString(),
                "offerId", offerId.toString(),
                "batched", offer.isBatched()
        ));

        afterCommit(() -> {
            try {
                redisTemplate.opsForZSet().remove(OFFER_EXPIRATIONS_ZSET, offerId.toString());
            } catch (Exception ignored) {
            }
            trackingPublisher.publishOrderStatus(order);
        });

        return Map.of(
                "offerId", offerId,
                "orderId", order.getId(),
                "riderId", riderId,
                "status", "ACCEPTED",
                "batched", offer.isBatched()
        );
    }

    private CandidateMatch findBestCandidate(OrderEntity order, Set<String> excluded) {
        CandidateMatch batchFallback = null;
        Instant now = Instant.now();
        boolean isSurgeOrder = order.getSurgeMultiplier() != null && order.getSurgeMultiplier().doubleValue() > 1.0;
        Set<UUID> seen = new HashSet<>();

        for (double radiusKm : SEARCH_RADII_KM) {
            List<UUID> geoCandidates = queryGeoRadius(order.getPickupLat(), order.getPickupLng(), radiusKm);
            for (int i = 0; i < geoCandidates.size(); i++) {
                UUID riderId = geoCandidates.get(i);
                if (!seen.add(riderId) || excluded.contains(riderId.toString())) {
                    continue;
                }
                if (!hasActiveHeartbeat(riderId)) {
                    continue;
                }
                RiderEntity rider = riderRepository.findById(riderId).orElse(null);
                if (rider == null || !rider.isOnline()) {
                    continue;
                }
                long pendingOffers = offerRepository.countByRiderIdAndStatusAndExpiresAtAfter(riderId, OfferStatus.PENDING, now);
                if ((rider.getActiveOrders() + pendingOffers) >= rider.getCapacity()) {
                    continue;
                }
                if (rider.getActiveOrders() == 0 && pendingOffers == 0) {
                    return new CandidateMatch(rider, false);
                }
                if (batchFallback == null && isRouteBatchCompatible(rider, order)) {
                    batchFallback = new CandidateMatch(rider, true);
                    if (isSurgeOrder && i >= 3) {
                        return batchFallback;
                    }
                }
            }
        }
        return batchFallback;
    }

    private List<UUID> queryGeoRadius(double lat, double lng, double radiusKm) {
        List<UUID> ordered = new ArrayList<>();
        try {
            GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().radius(
                    RiderLocationService.RIDERS_GEO_KEY,
                    new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS)),
                    RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs().sortAscending().limit(200)
            );
            if (results != null) {
                for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : results) {
                    ordered.add(UUID.fromString(r.getContent().getName()));
                }
            }
        } catch (Exception ignored) {
        }
        return ordered;
    }

    private boolean isRouteBatchCompatible(RiderEntity rider, OrderEntity newOrder) {
        List<OrderEntity> active = orderRepository.findByAssignedRiderIdAndStatusIn(
                rider.getId(), List.of(OrderStatus.READY, OrderStatus.PICKED_UP)
        );
        if (active.isEmpty()) return false;
        OrderEntity current = active.get(0);
        double pickupDist = GeoUtils.haversineMeters(
                current.getPickupLat(), current.getPickupLng(),
                newOrder.getPickupLat(), newOrder.getPickupLng());
        double dropoffDist = GeoUtils.haversineMeters(
                current.getDropoffLat(), current.getDropoffLng(),
                newOrder.getDropoffLat(), newOrder.getDropoffLng());
        return pickupDist <= BATCH_DETOUR_METERS && dropoffDist <= BATCH_DETOUR_METERS;
    }

    private boolean hasActiveHeartbeat(UUID riderId) {
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(RiderLocationService.HEARTBEAT_PREFIX + riderId));
        } catch (Exception e) {
            return true;
        }
    }

    private Set<String> getExcludedRiders(UUID orderId) {
        try {
            Set<String> s = redisTemplate.opsForSet().members(EXCLUDED_PREFIX + orderId);
            return s != null ? s : Set.of();
        } catch (Exception e) {
            return Set.of();
        }
    }

    public void excludeRider(UUID orderId, UUID riderId) {
        try {
            String key = EXCLUDED_PREFIX + orderId;
            redisTemplate.opsForSet().add(key, riderId.toString());
            redisTemplate.expire(key, Duration.ofHours(1));
        } catch (Exception ignored) {
        }
    }

    private void scheduleRetry(UUID orderId, long delayMs) {
        try {
            redisTemplate.opsForZSet().add(DISPATCH_RETRY_ZSET, orderId.toString(), System.currentTimeMillis() + delayMs);
        } catch (Exception ignored) {
        }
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

    private record CandidateMatch(RiderEntity rider, boolean batched) {}
}
