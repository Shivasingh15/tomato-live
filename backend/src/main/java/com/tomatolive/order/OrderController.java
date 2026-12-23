package com.tomatolive.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.common.AppException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;
    private final RestaurantRepository restaurantRepository;

    public OrderController(OrderService orderService, RestaurantRepository restaurantRepository) {
        this.orderService = orderService;
        this.restaurantRepository = restaurantRepository;
    }

    public record CreateOrderRequest(
            @NotNull @JsonAlias({"restaurant_id"}) UUID restaurantId,
            BigDecimal total,
            Object items,
            @JsonAlias({"dropoff_lat"}) Double dropoffLat,
            @JsonAlias({"dropoff_lng"}) Double dropoffLng
    ) {}

    public record UpdateStatusRequest(
            @NotNull OrderStatus status,
            String reason
    ) {}

    @PostMapping
    @PreAuthorize("hasAnyRole('CUSTOMER', 'ADMIN')")
    public ResponseEntity<OrderDto> createOrder(
            @AuthenticationPrincipal JwtPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest req) {
        if (principal == null) {
            throw new AppException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication required");
        }
        BigDecimal total = req.total() != null ? req.total() : new BigDecimal("299.00");
        OrderService.CreateOrderResult result = orderService.createOrder(
                principal.userId(),
                idempotencyKey,
                req.restaurantId(),
                total,
                req.items(),
                req.dropoffLat(),
                req.dropoffLng()
        );
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(result.order());
    }

    @GetMapping("/{id}")
    public ResponseEntity<OrderDto> getOrder(@PathVariable UUID id, @AuthenticationPrincipal JwtPrincipal principal) {
        return ResponseEntity.ok(orderService.getOrder(id, principal));
    }

    @GetMapping
    public ResponseEntity<List<OrderDto>> listOrders(@AuthenticationPrincipal JwtPrincipal principal) {
        return ResponseEntity.ok(orderService.listOrdersForPrincipal(principal));
    }

    @GetMapping("/restaurants")
    public ResponseEntity<List<RestaurantEntity>> listRestaurants() {
        return ResponseEntity.ok(restaurantRepository.findAll());
    }

    @PostMapping("/{id}/status")
    public ResponseEntity<OrderDto> updateStatus(
            @PathVariable UUID id,
            @AuthenticationPrincipal JwtPrincipal principal,
            @Valid @RequestBody UpdateStatusRequest req) {
        return ResponseEntity.ok(orderService.transitionStatus(id, req.status(), principal, req.reason()));
    }
}
