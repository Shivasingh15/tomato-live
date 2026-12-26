package com.tomatolive.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.common.AppException;
import com.tomatolive.dispatch.DispatchOfferEntity;
import com.tomatolive.dispatch.DispatchOfferRepository;
import com.tomatolive.order.*;
import com.tomatolive.rider.RiderEntity;
import com.tomatolive.rider.RiderRepository;
import com.tomatolive.tracking.TrackingPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);

    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final OrderEventRepository orderEventRepository;
    private final DispatchOfferRepository offerRepository;
    private final RiderRepository riderRepository;
    private final TrackingPublisher trackingPublisher;
    private final ObjectMapper objectMapper;
    private final String geminiApiKey;
    private final String geminiModel;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public SupportService(
            OrderRepository orderRepository,
            OrderService orderService,
            OrderEventRepository orderEventRepository,
            DispatchOfferRepository offerRepository,
            RiderRepository riderRepository,
            TrackingPublisher trackingPublisher,
            ObjectMapper objectMapper,
            @Value("${app.gemini.api-key:}") String geminiApiKey,
            @Value("${app.gemini.model:gemini-2.5-flash}") String geminiModel) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.orderEventRepository = orderEventRepository;
        this.offerRepository = offerRepository;
        this.riderRepository = riderRepository;
        this.trackingPublisher = trackingPublisher;
        this.objectMapper = objectMapper;
        this.geminiApiKey = geminiApiKey != null ? geminiApiKey.trim() : "";
        this.geminiModel = geminiModel != null ? geminiModel.trim() : "gemini-2.5-flash";
    }

    public Map<String, Object> ask(UUID orderId, String question, JwtPrincipal actor) {
        orderService.getOrder(orderId, actor);
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        String delayReason = classifyDelayReason(order);

        Map<String, Object> snapshot = toolGetOrderSnapshot(order);
        Map<String, Object> riderLoc = toolGetRiderLiveLocation(order);
        Map<String, Object> timeline = toolGetDispatchTimeline(order);

        String answer = null;
        String source = "grounded_deterministic";
        if (geminiApiKey != null && !geminiApiKey.isBlank()) {
            answer = callGeminiWithTools(order, question, delayReason);
            if (answer != null && !answer.isBlank()) {
                source = "gemini_function_calling";
            }
        }
        if (answer == null || answer.isBlank()) {
            answer = buildDeterministicGroundedAnswer(order, question, delayReason, riderLoc, timeline);
        }

        return Map.of(
                "orderId", orderId,
                "question", question,
                "answer", answer,
                "delayReason", delayReason,
                "source", source,
                "groundedData", Map.of(
                        "orderSnapshot", snapshot,
                        "riderLocation", riderLoc,
                        "dispatchTimeline", timeline
                )
        );
    }

    public String classifyDelayReason(OrderEntity order) {
        if (order.getStatus() == OrderStatus.PLACED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            return "PAYMENT_PENDING";
        }
        if (order.getStatus() == OrderStatus.ACCEPTED &&
                Duration.between(order.getAcceptedAt() != null ? order.getAcceptedAt() : order.getPlacedAt(), Instant.now()).toMinutes() >= 15) {
            return "KITCHEN_DELAY";
        }
        if (order.getStatus() == OrderStatus.READY && order.getAssignedRiderId() == null) {
            List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
            if (offers.isEmpty()) {
                return "NO_RIDER_AVAILABLE";
            }
            return "OFFER_TIMEOUT_RETRY";
        }
        if (order.getStatus() == OrderStatus.PICKED_UP && order.getPickedUpAt() != null &&
                Duration.between(order.getPickedUpAt(), Instant.now()).toMinutes() >= 25) {
            return "SLOW_TRANSIT";
        }
        return order.getDelayReason() != null ? order.getDelayReason() : "ON_TIME";
    }

    private Map<String, Object> toolGetOrderSnapshot(OrderEntity order) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("orderId", order.getId().toString());
        map.put("status", order.getStatus().name());
        map.put("paymentStatus", order.getPaymentStatus().name());
        map.put("total", order.getTotal());
        map.put("assignedRiderId", order.getAssignedRiderId() != null ? order.getAssignedRiderId().toString() : null);
        map.put("placedAt", order.getPlacedAt().toString());
        map.put("readyAt", order.getReadyAt() != null ? order.getReadyAt().toString() : null);
        map.put("pickedUpAt", order.getPickedUpAt() != null ? order.getPickedUpAt().toString() : null);
        map.put("deliveredAt", order.getDeliveredAt() != null ? order.getDeliveredAt().toString() : null);
        return map;
    }

    private Map<String, Object> toolGetRiderLiveLocation(OrderEntity order) {
        if (order.getAssignedRiderId() == null) {
            return Map.of("assigned", false);
        }
        RiderEntity rider = riderRepository.findById(order.getAssignedRiderId()).orElse(null);
        if (rider == null || rider.getCurrentLat() == null || rider.getCurrentLng() == null) {
            return Map.of("assigned", true, "riderId", order.getAssignedRiderId().toString(), "locationAvailable", false);
        }
        TrackingPublisher.EtaResult eta = trackingPublisher.computeEta(
                order, rider.getCurrentLat(), rider.getCurrentLng(), rider.getAvgSpeedKmh()
        );
        return Map.of(
                "assigned", true,
                "riderId", rider.getId().toString(),
                "lat", rider.getCurrentLat(),
                "lng", rider.getCurrentLng(),
                "etaSeconds", eta.etaSeconds(),
                "distanceMeters", Math.round(eta.distanceMeters()),
                "phase", eta.phase()
        );
    }

    private Map<String, Object> toolGetDispatchTimeline(OrderEntity order) {
        List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        List<OrderEventEntity> events = orderEventRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        return Map.of(
                "offerAttempts", offers.size(),
                "expiredOffers", offers.stream().filter(o -> o.getStatus().name().equals("EXPIRED")).count(),
                "events", events.stream().map(e -> Map.of("type", e.getEventType(), "at", e.getCreatedAt().toString())).toList()
        );
    }

    private String callGeminiWithTools(OrderEntity order, String question, String delayReason) {
        try {
            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + geminiModel + ":generateContent?key=" + geminiApiKey;

            List<Map<String, Object>> functionDeclarations = List.of(
                    Map.of(
                            "name", "get_order_snapshot",
                            "description", "Get current verified order status, payment status, and timestamps from PostgreSQL.",
                            "parameters", Map.of("type", "OBJECT", "properties", Map.of("orderId", Map.of("type", "STRING")), "required", List.of("orderId"))
                    ),
                    Map.of(
                            "name", "get_rider_live_location",
                            "description", "Get assigned rider's live GPS coordinates, distance, and ETA.",
                            "parameters", Map.of("type", "OBJECT", "properties", Map.of("orderId", Map.of("type", "STRING")), "required", List.of("orderId"))
                    ),
                    Map.of(
                            "name", "get_dispatch_timeline",
                            "description", "Get dispatch offer attempts, expirations, and order audit events.",
                            "parameters", Map.of("type", "OBJECT", "properties", Map.of("orderId", Map.of("type", "STRING")), "required", List.of("orderId"))
                    )
            );

            List<Map<String, Object>> contents = new ArrayList<>();
            contents.add(Map.of(
                    "role", "user",
                    "parts", List.of(Map.of("text",
                            "You are Tomato Live AI Support. NEVER invent or guess an order status, rider location, or ETA. " +
                            "Always call the provided tools for orderId=" + order.getId() + " before answering. " +
                            "Ops delay classification: " + delayReason + ". Customer question: " + question))
            ));

            Map<String, Object> body = Map.of(
                    "contents", contents,
                    "tools", List.of(Map.of("functionDeclarations", functionDeclarations)),
                    "toolConfig", Map.of("functionCallingConfig", Map.of("mode", "ANY"))
            );

            JsonNode firstResp = postGemini(url, body);
            JsonNode parts = firstResp.path("candidates").path(0).path("content").path("parts");
            List<Map<String, Object>> modelParts = new ArrayList<>();
            List<Map<String, Object>> toolResponses = new ArrayList<>();

            for (JsonNode part : parts) {
                modelParts.add(objectMapper.convertValue(part, Map.class));
                if (part.has("functionCall")) {
                    String fnName = part.get("functionCall").get("name").asText();
                    Map<String, Object> result = switch (fnName) {
                        case "get_order_snapshot" -> toolGetOrderSnapshot(order);
                        case "get_rider_live_location" -> toolGetRiderLiveLocation(order);
                        case "get_dispatch_timeline" -> toolGetDispatchTimeline(order);
                        default -> Map.of("error", "unknown tool");
                    };
                    toolResponses.add(Map.of("functionResponse", Map.of("name", fnName, "response", Map.of("result", result))));
                }
            }

            if (toolResponses.isEmpty()) {
                log.warn("Gemini did not invoke any tool for order {}; falling back", order.getId());
                return null;
            }

            contents.add(Map.of("role", "model", "parts", modelParts));
            contents.add(Map.of("role", "user", "parts", toolResponses));

            Map<String, Object> secondBody = Map.of(
                    "contents", contents,
                    "tools", List.of(Map.of("functionDeclarations", functionDeclarations))
            );
            JsonNode secondResp = postGemini(url, secondBody);
            JsonNode secondParts = secondResp.path("candidates").path(0).path("content").path("parts");
            for (JsonNode p : secondParts) {
                if (p.has("text") && !p.path("thought").asBoolean(false)) {
                    return p.get("text").asText();
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("Gemini function calling failed ({}), using deterministic fallback", e.getMessage());
            return null;
        }
    }

    private JsonNode postGemini(String url, Map<String, Object> body) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .timeout(Duration.ofSeconds(15))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            log.warn("Gemini HTTP {} response: {}", resp.statusCode(), resp.body());
            throw new IllegalStateException("Gemini API error: " + resp.statusCode());
        }
        return objectMapper.readTree(resp.body());
    }

    private String buildDeterministicGroundedAnswer(
            OrderEntity order,
            String question,
            String delayReason,
            Map<String, Object> riderLoc,
            Map<String, Object> timeline) {
        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(order.getId()).append(" is currently ").append(order.getStatus().name());
        sb.append(" (payment: ").append(order.getPaymentStatus().name()).append("). ");

        if (Boolean.TRUE.equals(riderLoc.get("assigned")) && riderLoc.containsKey("etaSeconds")) {
            long etaMin = Math.max(1, Math.round(((Number) riderLoc.get("etaSeconds")).doubleValue() / 60.0));
            double distKm = ((Number) riderLoc.get("distanceMeters")).doubleValue() / 1000.0;
            sb.append(String.format("Your assigned rider is %.2f km away with an estimated arrival of ~%d min. ", distKm, etaMin));
        } else if (order.getStatus() == OrderStatus.READY) {
            sb.append("Food is ready and dispatch is matching a nearby rider (attempts so far: ")
                    .append(timeline.get("offerAttempts")).append("). ");
        }

        if (!"ON_TIME".equals(delayReason)) {
            sb.append("Delay reason classification: ").append(delayReason).append(".");
        }
        return sb.toString().trim();
    }
}
