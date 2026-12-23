package com.tomatolive;

import com.tomatolive.common.AppException;
import com.tomatolive.common.GeoUtils;
import com.tomatolive.payment.PaymentWebhookService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class TomatoLiveUnitTests {

    @Test
    void hmacSignatureVerificationAcceptsValidAndRejectsForgedOrReplayed() {
        String secret = "whsec_aiopen_r2_test";
        PaymentWebhookService svc = new PaymentWebhookService(
                null, null, null, null, null, secret, 300
        );

        String body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"00000000-0000-0000-0000-000000000001\",\"amount\":450}}";
        long now = Instant.now().getEpochSecond();
        String sig = PaymentWebhookService.hmacSha256Hex(secret, now + "." + body);
        String header = "t=" + now + ",v1=" + sig;

        assertDoesNotThrow(() -> svc.verifySignature(header, body.getBytes(StandardCharsets.UTF_8)));

        // Forged signature
        String forgedHeader = "t=" + now + ",v1=deadbeef0000";
        assertThrows(AppException.class, () -> svc.verifySignature(forgedHeader, body.getBytes(StandardCharsets.UTF_8)));

        // Replayed old timestamp (>300s)
        long oldTs = now - 600;
        String oldSig = PaymentWebhookService.hmacSha256Hex(secret, oldTs + "." + body);
        assertThrows(AppException.class, () -> svc.verifySignature("t=" + oldTs + ",v1=" + oldSig, body.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void geoUtilsComputesReasonableDistanceAndEta() {
        double dist = GeoUtils.haversineMeters(12.9716, 77.5946, 12.9816, 77.6046);
        assertTrue(dist > 1400 && dist < 1700);
        int eta = GeoUtils.estimateEtaSeconds(GeoUtils.toRoadDistanceMeters(dist), 25.0, 60);
        assertTrue(eta > 250 && eta < 450);
    }
}
