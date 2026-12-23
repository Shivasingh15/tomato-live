package com.tomatolive.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.common.AppException;
import com.tomatolive.order.*;
import com.tomatolive.tracking.TrackingPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final TrackingPublisher trackingPublisher;
    private final ObjectMapper objectMapper;
    private final String webhookSecret;
    private final long replayToleranceSeconds;

    public PaymentWebhookService(
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            OrderService orderService,
            TrackingPublisher trackingPublisher,
            ObjectMapper objectMapper,
            @Value("${app.payment.webhook-secret}") String webhookSecret,
            @Value("${app.payment.replay-tolerance-seconds:300}") long replayToleranceSeconds) {
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.trackingPublisher = trackingPublisher;
        this.objectMapper = objectMapper;
        this.webhookSecret = webhookSecret;
        this.replayToleranceSeconds = replayToleranceSeconds;
    }

    @Transactional
    public Map<String, Object> processWebhook(String signatureHeader, byte[] rawBody) {
        verifySignature(signatureHeader, rawBody);

        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception e) {
            throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Malformed webhook JSON");
        }

        String eventId = root.path("id").asText("");
        String type = root.path("type").asText("");
        JsonNode data = root.path("data");
        String orderIdStr = data.path("order_id").asText("");
        BigDecimal amount = data.has("amount") ? data.get("amount").decimalValue() : BigDecimal.ZERO;

        if (eventId.isBlank() || type.isBlank() || orderIdStr.isBlank()) {
            throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_PAYLOAD", "Missing id, type, or data.order_id");
        }

        if (paymentEventRepository.existsById(eventId)) {
            return Map.of("received", true, "duplicate", true, "eventId", eventId);
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(orderIdStr);
        } catch (IllegalArgumentException e) {
            throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_ORDER_ID", "Invalid order_id UUID");
        }

        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if ("payment.succeeded".equals(type)) {
            if (!data.has("amount") || amount == null || amount.compareTo(order.getTotal()) != 0) {
                throw new AppException(HttpStatus.BAD_REQUEST, "PAYMENT_AMOUNT_MISMATCH",
                        "Payment amount " + amount + " does not match order total " + order.getTotal());
            }
        }

        int inserted = paymentEventRepository.insertIfAbsent(
                eventId, orderId, type, amount != null ? amount : BigDecimal.ZERO, Instant.now()
        );
        if (inserted == 0) {
            return Map.of("received", true, "duplicate", true, "eventId", eventId);
        }

        if ("payment.succeeded".equals(type)) {
            order.setPaymentStatus(PaymentStatus.SUCCEEDED);
            if (order.getStatus() == OrderStatus.PLACED) {
                order.setStatus(OrderStatus.ACCEPTED);
                order.setAcceptedAt(Instant.now());
            }
            order.setUpdatedAt(Instant.now());
            orderRepository.save(order);
            orderService.recordEvent(order.getId(), "PAYMENT_SUCCEEDED", Map.of("eventId", eventId, "amount", amount));

            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        trackingPublisher.publishOrderStatus(order);
                    }
                });
            } else {
                trackingPublisher.publishOrderStatus(order);
            }
        } else if ("payment.failed".equals(type)) {
            order.setPaymentStatus(PaymentStatus.FAILED);
            order.setUpdatedAt(Instant.now());
            orderRepository.save(order);
            orderService.recordEvent(order.getId(), "PAYMENT_FAILED", Map.of("eventId", eventId));
        }

        return Map.of("received", true, "duplicate", false, "eventId", eventId, "orderStatus", order.getStatus().name());
    }

    public void verifySignature(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new AppException(HttpStatus.UNAUTHORIZED, "MISSING_SIGNATURE", "Missing X-Signature header");
        }

        String timestampStr = null;
        String v1Hex = null;
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                timestampStr = trimmed.substring(2);
            } else if (trimmed.startsWith("v1=")) {
                v1Hex = trimmed.substring(3);
            }
        }

        if (timestampStr == null || v1Hex == null) {
            throw new AppException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE_FORMAT", "X-Signature must contain t= and v1=");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException e) {
            throw new AppException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE_TIMESTAMP", "Invalid timestamp in X-Signature");
        }

        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > replayToleranceSeconds) {
            throw new AppException(HttpStatus.UNAUTHORIZED, "WEBHOOK_REPLAY_EXPIRED", "Webhook timestamp outside tolerance window");
        }

        String signedPayload = timestampStr + "." + new String(rawBody, StandardCharsets.UTF_8);
        String expectedHex = hmacSha256Hex(webhookSecret, signedPayload);

        boolean matches = MessageDigest.isEqual(
                expectedHex.getBytes(StandardCharsets.UTF_8),
                v1Hex.toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
        if (!matches) {
            throw new AppException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    public static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }
}
