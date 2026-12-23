package com.tomatolive.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.common.GeoUtils;
import com.tomatolive.order.OrderEntity;
import com.tomatolive.order.OrderStatus;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class TrackingPublisher {

    public static final String CHANNEL_PREFIX = "order:track:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public TrackingPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public void publishOrderStatus(OrderEntity order) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("event", "order_status");
        payload.put("orderId", order.getId().toString());
        payload.put("status", order.getStatus().name());
        payload.put("paymentStatus", order.getPaymentStatus().name());
        payload.put("assignedRiderId", order.getAssignedRiderId() != null ? order.getAssignedRiderId().toString() : null);
        payload.put("timestamp", Instant.now().toString());
        publish(order.getId(), payload);
    }

    public void publishRiderLocationAndEta(OrderEntity order, UUID riderId, double riderLat, double riderLng, double speedKmh) {
        Instant now = Instant.now();
        Map<String, Object> locPayload = Map.of(
                "event", "rider_location",
                "orderId", order.getId().toString(),
                "riderId", riderId.toString(),
                "lat", riderLat,
                "lng", riderLng,
                "timestamp", now.toString()
        );
        publish(order.getId(), locPayload);

        EtaResult eta = computeEta(order, riderLat, riderLng, speedKmh);
        Map<String, Object> etaPayload = Map.of(
                "event", "eta_update",
                "orderId", order.getId().toString(),
                "etaSeconds", eta.etaSeconds(),
                "distanceMeters", Math.round(eta.distanceMeters()),
                "phase", eta.phase(),
                "timestamp", now.toString()
        );
        publish(order.getId(), etaPayload);
    }

    public EtaResult computeEta(OrderEntity order, double riderLat, double riderLng, double speedKmh) {
        if (order.getStatus() == OrderStatus.PICKED_UP) {
            double direct = GeoUtils.haversineMeters(riderLat, riderLng, order.getDropoffLat(), order.getDropoffLng());
            double road = GeoUtils.toRoadDistanceMeters(direct);
            int eta = GeoUtils.estimateEtaSeconds(road, speedKmh, 60);
            return new EtaResult(eta, road, "TO_CUSTOMER");
        }
        double toRest = GeoUtils.haversineMeters(riderLat, riderLng, order.getPickupLat(), order.getPickupLng());
        double restToCust = GeoUtils.haversineMeters(order.getPickupLat(), order.getPickupLng(), order.getDropoffLat(), order.getDropoffLng());
        double road = GeoUtils.toRoadDistanceMeters(toRest + restToCust);
        int eta = GeoUtils.estimateEtaSeconds(road, speedKmh, 120);
        return new EtaResult(eta, road, "TO_RESTAURANT");
    }

    private void publish(UUID orderId, Map<String, Object> payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            redisTemplate.convertAndSend(CHANNEL_PREFIX + orderId, json);
        } catch (Exception ignored) {
        }
    }

    public record EtaResult(int etaSeconds, double distanceMeters, String phase) {}
}
