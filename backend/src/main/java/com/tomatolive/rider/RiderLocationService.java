package com.tomatolive.rider;

import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.AppException;
import com.tomatolive.common.GeoUtils;
import com.tomatolive.order.OrderEntity;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.tracking.TrackingPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class RiderLocationService {

    public static final String RIDERS_GEO_KEY = "riders:geo";
    public static final String HEARTBEAT_PREFIX = "rider:heartbeat:";
    public static final String LAST_POS_PREFIX = "rider:last_pos:";

    private final RiderRepository riderRepository;
    private final OrderRepository orderRepository;
    private final StringRedisTemplate redisTemplate;
    private final TrackingPublisher trackingPublisher;
    private final long offlineSeconds;

    public RiderLocationService(
            RiderRepository riderRepository,
            OrderRepository orderRepository,
            StringRedisTemplate redisTemplate,
            TrackingPublisher trackingPublisher,
            @Value("${app.dispatch.rider-offline-seconds:60}") long offlineSeconds) {
        this.riderRepository = riderRepository;
        this.orderRepository = orderRepository;
        this.redisTemplate = redisTemplate;
        this.trackingPublisher = trackingPublisher;
        this.offlineSeconds = offlineSeconds;
    }

    @Transactional
    public Map<String, Object> updateLocation(UUID riderId, double lat, double lng, JwtPrincipal actor) {
        RiderEntity rider = riderRepository.findById(riderId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));

        if (actor != null && actor.role() == UserRole.RIDER && !rider.getUserId().equals(actor.userId())) {
            throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot update another rider's location");
        }

        Instant now = Instant.now();
        double speedKmh = computeEwmaSpeed(rider, lat, lng, now);

        rider.setCurrentLat(lat);
        rider.setCurrentLng(lng);
        rider.setAvgSpeedKmh(speedKmh);
        rider.setOnline(true);
        rider.setLastSeenAt(now);
        riderRepository.save(rider);

        try {
            redisTemplate.opsForGeo().add(RIDERS_GEO_KEY, new Point(lng, lat), riderId.toString());
            redisTemplate.opsForValue().set(
                    HEARTBEAT_PREFIX + riderId,
                    String.valueOf(now.toEpochMilli()),
                    Duration.ofSeconds(offlineSeconds)
            );
            redisTemplate.opsForHash().putAll(LAST_POS_PREFIX + riderId, Map.of(
                    "lat", String.valueOf(lat),
                    "lng", String.valueOf(lng),
                    "ts", String.valueOf(now.toEpochMilli()),
                    "speed", String.valueOf(speedKmh)
            ));
            redisTemplate.expire(LAST_POS_PREFIX + riderId, Duration.ofSeconds(120));
        } catch (Exception ignored) {
        }

        List<OrderEntity> activeOrders = orderRepository.findByAssignedRiderIdAndStatusIn(
                riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP)
        );
        for (OrderEntity order : activeOrders) {
            trackingPublisher.publishRiderLocationAndEta(order, riderId, lat, lng, speedKmh);
        }

        return Map.of(
                "riderId", riderId,
                "online", true,
                "lat", lat,
                "lng", lng,
                "avgSpeedKmh", Math.round(speedKmh * 10.0) / 10.0,
                "lastSeenAt", now.toString()
        );
    }

    @Scheduled(fixedDelay = 10_000)
    @Transactional
    public void sweepOfflineRiders() {
        Instant cutoff = Instant.now().minusSeconds(offlineSeconds);
        List<RiderEntity> stale = riderRepository.findByOnlineTrueAndLastSeenAtBefore(cutoff);
        for (RiderEntity rider : stale) {
            rider.setOnline(false);
            riderRepository.save(rider);
            try {
                redisTemplate.opsForZSet().remove(RIDERS_GEO_KEY, rider.getId().toString());
                redisTemplate.delete(HEARTBEAT_PREFIX + rider.getId());
            } catch (Exception ignored) {
            }
        }
    }

    private double computeEwmaSpeed(RiderEntity rider, double newLat, double newLng, Instant now) {
        if (rider.getCurrentLat() == null || rider.getCurrentLng() == null || rider.getLastSeenAt() == null) {
            return rider.getAvgSpeedKmh();
        }
        long elapsedMs = now.toEpochMilli() - rider.getLastSeenAt().toEpochMilli();
        if (elapsedMs < 1000 || elapsedMs > 120_000) {
            return rider.getAvgSpeedKmh();
        }
        double distMeters = GeoUtils.haversineMeters(rider.getCurrentLat(), rider.getCurrentLng(), newLat, newLng);
        double instKmh = (distMeters / 1000.0) / (elapsedMs / 3_600_000.0);
        if (instKmh < 1.0 || instKmh > 90.0) {
            return rider.getAvgSpeedKmh();
        }
        return 0.7 * rider.getAvgSpeedKmh() + 0.3 * instKmh;
    }
}
