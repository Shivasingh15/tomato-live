package com.tomatolive.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.order.OrderDto;
import com.tomatolive.order.OrderEntity;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderService;
import com.tomatolive.rider.RiderEntity;
import com.tomatolive.rider.RiderRepository;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class SseTrackingService implements MessageListener {

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final RiderRepository riderRepository;
    private final TrackingPublisher trackingPublisher;
    private final ObjectMapper objectMapper;

    public SseTrackingService(
            OrderRepository orderRepository,
            OrderService orderService,
            RiderRepository riderRepository,
            TrackingPublisher trackingPublisher,
            ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.riderRepository = riderRepository;
        this.trackingPublisher = trackingPublisher;
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(UUID orderId, JwtPrincipal principal) {
        OrderDto orderDto = orderService.getOrder(orderId, principal);
        SseEmitter emitter = new SseEmitter(0L);
        emitters.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        emitter.onCompletion(() -> removeEmitter(orderId, emitter));
        emitter.onTimeout(() -> removeEmitter(orderId, emitter));
        emitter.onError(e -> removeEmitter(orderId, emitter));

        sendInitialSnapshot(emitter, orderDto);
        return emitter;
    }

    private void sendInitialSnapshot(SseEmitter emitter, OrderDto order) {
        try {
            emitter.send(SseEmitter.event()
                    .name("order_status")
                    .data(Map.of(
                            "event", "order_status",
                            "orderId", order.id().toString(),
                            "status", order.status().name(),
                            "paymentStatus", order.paymentStatus().name(),
                            "assignedRiderId", order.assignedRiderId() != null ? order.assignedRiderId().toString() : "",
                            "timestamp", Instant.now().toString()
                    )));

            if (order.assignedRiderId() != null) {
                RiderEntity rider = riderRepository.findById(order.assignedRiderId()).orElse(null);
                OrderEntity entity = orderRepository.findById(order.id()).orElse(null);
                if (rider != null && entity != null && rider.getCurrentLat() != null && rider.getCurrentLng() != null) {
                    emitter.send(SseEmitter.event()
                            .name("rider_location")
                            .data(Map.of(
                                    "event", "rider_location",
                                    "orderId", order.id().toString(),
                                    "riderId", rider.getId().toString(),
                                    "lat", rider.getCurrentLat(),
                                    "lng", rider.getCurrentLng(),
                                    "timestamp", Instant.now().toString()
                            )));
                    TrackingPublisher.EtaResult eta = trackingPublisher.computeEta(
                            entity, rider.getCurrentLat(), rider.getCurrentLng(), rider.getAvgSpeedKmh()
                    );
                    emitter.send(SseEmitter.event()
                            .name("eta_update")
                            .data(Map.of(
                                    "event", "eta_update",
                                    "orderId", order.id().toString(),
                                    "etaSeconds", eta.etaSeconds(),
                                    "distanceMeters", Math.round(eta.distanceMeters()),
                                    "phase", eta.phase(),
                                    "timestamp", Instant.now().toString()
                            )));
                }
            }
        } catch (Exception e) {
            emitter.completeWithError(e);
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        if (!channel.startsWith(TrackingPublisher.CHANNEL_PREFIX)) {
            return;
        }
        UUID orderId;
        try {
            orderId = UUID.fromString(channel.substring(TrackingPublisher.CHANNEL_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            return;
        }

        List<SseEmitter> list = emitters.get(orderId);
        if (list == null || list.isEmpty()) {
            return;
        }

        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        String eventName = "message";
        try {
            JsonNode node = objectMapper.readTree(body);
            if (node.has("event")) {
                eventName = node.get("event").asText("message");
            }
        } catch (Exception ignored) {
        }

        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(body));
            } catch (Exception e) {
                removeEmitter(orderId, emitter);
            }
        }
    }

    @Scheduled(fixedDelay = 15_000)
    public void sendHeartbeats() {
        emitters.forEach((orderId, list) -> {
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().name("heartbeat").data("ping"));
                } catch (Exception e) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        List<SseEmitter> list = emitters.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(orderId);
            }
        }
    }
}
