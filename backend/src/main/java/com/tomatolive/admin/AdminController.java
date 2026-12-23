package com.tomatolive.admin;

import com.tomatolive.order.OrderEntity;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.rider.RiderEntity;
import com.tomatolive.rider.RiderRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;

    public AdminController(OrderRepository orderRepository, RiderRepository riderRepository) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
    }

    @GetMapping("/metrics")
    public ResponseEntity<Map<String, Object>> getMetrics() {
        List<RiderEntity> allRiders = riderRepository.findAll();
        long onlineRiders = allRiders.stream().filter(RiderEntity::isOnline).count();
        int totalCapacity = allRiders.stream().filter(RiderEntity::isOnline).mapToInt(RiderEntity::getCapacity).sum();
        int usedCapacity = allRiders.stream().filter(RiderEntity::isOnline).mapToInt(RiderEntity::getActiveOrders).sum();

        Map<String, Long> statusCounts = new LinkedHashMap<>();
        for (OrderStatus s : OrderStatus.values()) {
            statusCounts.put(s.name(), orderRepository.countByStatus(s));
        }

        List<OrderEntity> recent = orderRepository.findTop50ByOrderByPlacedAtDesc();
        long delayedCount = recent.stream()
                .filter(o -> o.getDelayReason() != null && !"ON_TIME".equals(o.getDelayReason()))
                .count();

        return ResponseEntity.ok(Map.of(
                "totalRiders", allRiders.size(),
                "onlineRiders", onlineRiders,
                "totalOnlineCapacity", totalCapacity,
                "usedCapacity", usedCapacity,
                "ordersByStatus", statusCounts,
                "delayedOrdersInRecent50", delayedCount
        ));
    }

    @GetMapping("/riders")
    public ResponseEntity<List<RiderEntity>> listRiders() {
        return ResponseEntity.ok(riderRepository.findAll());
    }
}
