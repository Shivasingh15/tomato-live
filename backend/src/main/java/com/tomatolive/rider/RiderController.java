package com.tomatolive.rider;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.AppException;
import com.tomatolive.dispatch.DispatchOfferEntity;
import com.tomatolive.dispatch.DispatchOfferRepository;
import com.tomatolive.dispatch.DispatchService;
import com.tomatolive.dispatch.OfferStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderController {

    private final RiderLocationService locationService;
    private final DispatchOfferRepository offerRepository;
    private final DispatchService dispatchService;
    private final RiderRepository riderRepository;

    public RiderController(
            RiderLocationService locationService,
            DispatchOfferRepository offerRepository,
            DispatchService dispatchService,
            RiderRepository riderRepository) {
        this.locationService = locationService;
        this.offerRepository = offerRepository;
        this.dispatchService = dispatchService;
        this.riderRepository = riderRepository;
    }

    public record LocationPingRequest(@NotNull Double lat, @NotNull Double lng) {}

    public record RiderOfferItem(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("is_batched") boolean isBatched
    ) {}

    public record RiderOffersResponse(List<RiderOfferItem> offers) {}

    @PostMapping("/{id}/location")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> updateLocation(
            @PathVariable UUID id,
            @AuthenticationPrincipal JwtPrincipal principal,
            @Valid @RequestBody LocationPingRequest req) {
        return ResponseEntity.ok(locationService.updateLocation(id, req.lat(), req.lng(), principal));
    }

    @GetMapping("/{id}/offers")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<RiderOffersResponse> getOffers(
            @PathVariable UUID id,
            @AuthenticationPrincipal JwtPrincipal principal) {
        RiderEntity rider = riderRepository.findById(id)
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));
        if (principal != null && principal.role() == UserRole.RIDER && !rider.getUserId().equals(principal.userId())) {
            throw new AppException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot view another rider's offers");
        }
        List<DispatchOfferEntity> pending = offerRepository.findByRiderIdAndStatusAndExpiresAtAfter(
                id, OfferStatus.PENDING, Instant.now()
        );
        List<RiderOfferItem> items = pending.stream()
                .map(o -> new RiderOfferItem(o.getId(), o.getOrderId(), o.getExpiresAt(), o.isBatched()))
                .toList();
        return ResponseEntity.ok(new RiderOffersResponse(items));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal JwtPrincipal principal) {
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId, principal));
    }

    @GetMapping("/me")
    public ResponseEntity<RiderEntity> getMyRiderProfile(@AuthenticationPrincipal JwtPrincipal principal) {
        RiderEntity rider = riderRepository.findByUserId(principal.userId())
                .orElseThrow(() -> new AppException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider profile not found"));
        return ResponseEntity.ok(rider);
    }
}
