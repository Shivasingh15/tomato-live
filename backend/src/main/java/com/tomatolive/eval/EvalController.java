package com.tomatolive.eval;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomatolive.auth.JwtService;
import com.tomatolive.auth.UserEntity;
import com.tomatolive.auth.UserRepository;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.AppException;
import com.tomatolive.common.GeoUtils;
import com.tomatolive.order.OrderEntity;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.order.RestaurantEntity;
import com.tomatolive.order.RestaurantRepository;
import com.tomatolive.rider.RiderEntity;
import com.tomatolive.rider.RiderRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final boolean evalEnabled;
    private final UserRepository userRepository;
    private final RiderRepository riderRepository;
    private final RestaurantRepository restaurantRepository;
    private final OrderRepository orderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final StringRedisTemplate redisTemplate;

    public EvalController(
            @Value("${app.eval.enabled:false}") boolean evalEnabled,
            UserRepository userRepository,
            RiderRepository riderRepository,
            RestaurantRepository restaurantRepository,
            OrderRepository orderRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            StringRedisTemplate redisTemplate) {
        this.evalEnabled = evalEnabled;
        this.userRepository = userRepository;
        this.riderRepository = riderRepository;
        this.restaurantRepository = restaurantRepository;
        this.orderRepository = orderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.redisTemplate = redisTemplate;
    }

    public record NearLocation(double lat, double lng) {}

    public record EvalActorsRequest(
            int riders,
            int restaurants,
            int customers,
            NearLocation near,
            @JsonAlias({"rider_capacity", "riderCapacity"}) Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}
    public record RestaurantActor(UUID id, String token) {}
    public record CustomerActor(UUID id, String token) {}
    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<RestaurantActor> restaurants,
            List<CustomerActor> customers
    ) {}

    @PostMapping("/actors")
    @Transactional
    public ResponseEntity<EvalActorsResponse> createActors(@RequestBody EvalActorsRequest req) {
        if (!evalEnabled) {
            throw new AppException(HttpStatus.NOT_FOUND, "EVAL_DISABLED", "Eval endpoints are disabled");
        }

        double baseLat = req.near() != null ? req.near().lat() : 12.9716;
        double baseLng = req.near() != null ? req.near().lng() : 77.5946;
        int capacity = req.riderCapacity() != null && req.riderCapacity() >= 1 ? req.riderCapacity() : 2;
        String defaultHash = passwordEncoder.encode("eval-pass-123");
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        List<RiderActor> riderActors = new ArrayList<>();
        for (int i = 0; i < req.riders(); i++) {
            UUID userId = UUID.randomUUID();
            String email = "rider-" + suffix + "-" + i + "@eval.tomato.local";
            UserEntity user = saveUser(userId, email, "Eval Rider " + i, UserRole.RIDER, defaultHash);

            double lat = i == 0 ? baseLat - 0.001 : baseLat + (i % 5 - 2) * 0.0025;
            double lng = i == 0 ? baseLng - 0.001 : baseLng + (i / 5 - 2) * 0.0025;

            RiderEntity rider = new RiderEntity();
            rider.setId(UUID.randomUUID());
            rider.setUserId(user.getId());
            rider.setCapacity(capacity);
            rider.setActiveOrders(0);
            rider.setOnline(true);
            rider.setCurrentLat(lat);
            rider.setCurrentLng(lng);
            rider.setLastSeenAt(Instant.now());
            riderRepository.save(rider);

            try {
                redisTemplate.opsForGeo().add("riders:geo", new Point(lng, lat), rider.getId().toString());
                redisTemplate.opsForValue().set("rider:heartbeat:" + rider.getId(), String.valueOf(System.currentTimeMillis()), Duration.ofSeconds(60));
            } catch (Exception ignored) {
            }

            String token = jwtService.generateToken(user.getId(), email, UserRole.RIDER);
            riderActors.add(new RiderActor(rider.getId(), token, capacity));
        }

        List<RestaurantActor> restaurantActors = new ArrayList<>();
        for (int i = 0; i < req.restaurants(); i++) {
            UUID userId = UUID.randomUUID();
            String email = "rest-" + suffix + "-" + i + "@eval.tomato.local";
            UserEntity user = saveUser(userId, email, "Eval Restaurant " + i, UserRole.RESTAURANT, defaultHash);

            double lat = baseLat + (i % 3 - 1) * 0.0015;
            double lng = baseLng + (i / 3 - 1) * 0.0015;

            RestaurantEntity rest = new RestaurantEntity();
            rest.setId(UUID.randomUUID());
            rest.setOwnerUserId(user.getId());
            rest.setName("Tomato Kitchen " + i);
            rest.setLat(lat);
            rest.setLng(lng);
            rest.setZoneId(GeoUtils.zoneIdFor(lat, lng));
            restaurantRepository.save(rest);

            String token = jwtService.generateToken(user.getId(), email, UserRole.RESTAURANT);
            restaurantActors.add(new RestaurantActor(rest.getId(), token));
        }

        List<CustomerActor> customerActors = new ArrayList<>();
        for (int i = 0; i < req.customers(); i++) {
            UUID userId = UUID.randomUUID();
            String email = "cust-" + suffix + "-" + i + "@eval.tomato.local";
            UserEntity user = saveUser(userId, email, "Eval Customer " + i, UserRole.CUSTOMER, defaultHash);
            String token = jwtService.generateToken(user.getId(), email, UserRole.CUSTOMER);
            customerActors.add(new CustomerActor(user.getId(), token));
        }

        return ResponseEntity.ok(new EvalActorsResponse(riderActors, restaurantActors, customerActors));
    }

    @GetMapping("/metrics")
    public ResponseEntity<Map<String, Object>> getDemoMetrics() {
        if (!evalEnabled) {
            throw new AppException(HttpStatus.NOT_FOUND, "EVAL_DISABLED", "Eval endpoints are disabled");
        }
        List<RiderEntity> allRiders = riderRepository.findAll();
        long onlineRiders = allRiders.stream().filter(RiderEntity::isOnline).count();
        int totalCapacity = allRiders.stream().filter(RiderEntity::isOnline).mapToInt(RiderEntity::getCapacity).sum();
        int usedCapacity = allRiders.stream().filter(RiderEntity::isOnline).mapToInt(RiderEntity::getActiveOrders).sum();

        Map<String, Long> statusCounts = new LinkedHashMap<>();
        for (OrderStatus s : OrderStatus.values()) {
            statusCounts.put(s.name(), orderRepository.countByStatus(s));
        }
        long delayedCount = orderRepository.findTop50ByOrderByPlacedAtDesc().stream()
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
    public ResponseEntity<List<Map<String, Object>>> getDemoRiders() {
        if (!evalEnabled) {
            throw new AppException(HttpStatus.NOT_FOUND, "EVAL_DISABLED", "Eval endpoints are disabled");
        }
        List<Map<String, Object>> summary = riderRepository.findAll().stream()
                .map(r -> Map.<String, Object>of(
                        "id", r.getId(),
                        "online", r.isOnline(),
                        "activeOrders", r.getActiveOrders(),
                        "capacity", r.getCapacity(),
                        "avgSpeedKmh", r.getAvgSpeedKmh()
                ))
                .toList();
        return ResponseEntity.ok(summary);
    }

    private UserEntity saveUser(UUID id, String email, String name, UserRole role, String passwordHash) {
        UserEntity user = new UserEntity();
        user.setId(id);
        user.setEmail(email);
        user.setName(name);
        user.setRole(role);
        user.setPasswordHash(passwordHash);
        user.setCreatedAt(Instant.now());
        return userRepository.save(user);
    }
}
