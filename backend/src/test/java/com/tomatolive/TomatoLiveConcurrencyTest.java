package com.tomatolive;

import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.auth.UserEntity;
import com.tomatolive.auth.UserRepository;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.AppException;
import com.tomatolive.dispatch.DispatchOfferEntity;
import com.tomatolive.dispatch.DispatchOfferRepository;
import com.tomatolive.dispatch.DispatchService;
import com.tomatolive.dispatch.OfferStatus;
import com.tomatolive.order.*;
import com.tomatolive.rider.RiderEntity;
import com.tomatolive.rider.RiderLocationService;
import com.tomatolive.rider.RiderRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class TomatoLiveConcurrencyTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired private UserRepository userRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderService orderService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DispatchOfferRepository offerRepository;
    @Autowired private DispatchService dispatchService;
    @Autowired private RiderLocationService riderLocationService;

    @Test
    void concurrentOfferAcceptancePreventsDoubleAssignment() throws Exception {
        UUID custId = UUID.randomUUID();
        UserEntity cust = new UserEntity();
        cust.setId(custId);
        cust.setEmail("race-cust@test.local");
        cust.setName("Race Customer");
        cust.setPasswordHash("x");
        cust.setRole(UserRole.CUSTOMER);
        userRepository.save(cust);

        UUID restOwnerId = UUID.randomUUID();
        UserEntity restOwner = new UserEntity();
        restOwner.setId(restOwnerId);
        restOwner.setEmail("race-rest@test.local");
        restOwner.setName("Race Rest");
        restOwner.setPasswordHash("x");
        restOwner.setRole(UserRole.RESTAURANT);
        userRepository.save(restOwner);

        RestaurantEntity rest = new RestaurantEntity();
        rest.setId(UUID.randomUUID());
        rest.setOwnerUserId(restOwnerId);
        rest.setName("Race Kitchen");
        rest.setLat(12.9716);
        rest.setLng(77.5946);
        rest.setZoneId("648:3879");
        restaurantRepository.save(rest);

        UUID riderUserId = UUID.randomUUID();
        UserEntity riderUser = new UserEntity();
        riderUser.setId(riderUserId);
        riderUser.setEmail("race-rider@test.local");
        riderUser.setName("Race Rider");
        riderUser.setPasswordHash("x");
        riderUser.setRole(UserRole.RIDER);
        userRepository.save(riderUser);

        RiderEntity rider = new RiderEntity();
        rider.setId(UUID.randomUUID());
        rider.setUserId(riderUserId);
        rider.setCapacity(2);
        rider.setActiveOrders(0);
        rider.setOnline(true);
        rider.setLastSeenAt(Instant.now());
        riderRepository.save(rider);

        var created = orderService.createOrder(
                custId, "race-idem-1", rest.getId(), new BigDecimal("450.00"), List.of(), 12.98, 77.60
        );
        OrderEntity order = orderRepository.findById(created.order().id()).orElseThrow();
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.setStatus(OrderStatus.READY);
        orderRepository.save(order);

        DispatchOfferEntity offer = new DispatchOfferEntity();
        offer.setId(UUID.randomUUID());
        offer.setOrderId(order.getId());
        offer.setRiderId(rider.getId());
        offer.setStatus(OfferStatus.PENDING);
        offer.setExpiresAt(Instant.now().plusSeconds(30));
        offerRepository.save(offer);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        JwtPrincipal riderPrincipal = new JwtPrincipal(riderUserId, riderUser.getEmail(), UserRole.RIDER);

        List<Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                try {
                    startLatch.await();
                    dispatchService.acceptOffer(rider.getId(), offer.getId(), riderPrincipal);
                    successes.incrementAndGet();
                } catch (AppException ignored) {
                } catch (Exception ignored) {
                }
            }));
        }
        startLatch.countDown();
        for (Future<?> f : futures) f.get();
        pool.shutdown();

        assertEquals(1, successes.get(), "Exactly one thread must win offer acceptance");
        RiderEntity updatedRider = riderRepository.findById(rider.getId()).orElseThrow();
        assertEquals(1, updatedRider.getActiveOrders());
    }

    @Test
    void dispatchReservesCapacityAcrossPendingOffers() {
        UUID custId = UUID.randomUUID();
        UserEntity cust = new UserEntity();
        cust.setId(custId);
        cust.setEmail("cap-cust@test.local");
        cust.setName("Cap Customer");
        cust.setPasswordHash("x");
        cust.setRole(UserRole.CUSTOMER);
        userRepository.save(cust);

        UUID restOwnerId = UUID.randomUUID();
        UserEntity restOwner = new UserEntity();
        restOwner.setId(restOwnerId);
        restOwner.setEmail("cap-rest@test.local");
        restOwner.setName("Cap Rest");
        restOwner.setPasswordHash("x");
        restOwner.setRole(UserRole.RESTAURANT);
        userRepository.save(restOwner);

        RestaurantEntity rest = new RestaurantEntity();
        rest.setId(UUID.randomUUID());
        rest.setOwnerUserId(restOwnerId);
        rest.setName("Cap Kitchen");
        rest.setLat(12.9716);
        rest.setLng(77.5946);
        rest.setZoneId("648:3879");
        restaurantRepository.save(rest);

        UUID riderUserId = UUID.randomUUID();
        UserEntity riderUser = new UserEntity();
        riderUser.setId(riderUserId);
        riderUser.setEmail("cap-rider@test.local");
        riderUser.setName("Cap Rider");
        riderUser.setPasswordHash("x");
        riderUser.setRole(UserRole.RIDER);
        userRepository.save(riderUser);

        RiderEntity rider = new RiderEntity();
        rider.setId(UUID.randomUUID());
        rider.setUserId(riderUserId);
        rider.setCapacity(1);
        rider.setActiveOrders(0);
        rider.setOnline(true);
        rider.setLastSeenAt(Instant.now());
        riderRepository.save(rider);

        riderLocationService.updateLocation(rider.getId(), 12.9716, 77.5946, null);

        var o1 = orderService.createOrder(custId, "cap-1", rest.getId(), new BigDecimal("200.00"), List.of(), 12.98, 77.60).order();
        var o2 = orderService.createOrder(custId, "cap-2", rest.getId(), new BigDecimal("200.00"), List.of(), 12.98, 77.60).order();

        for (UUID oid : List.of(o1.id(), o2.id())) {
            OrderEntity oe = orderRepository.findById(oid).orElseThrow();
            oe.setPaymentStatus(PaymentStatus.SUCCEEDED);
            oe.setStatus(OrderStatus.READY);
            orderRepository.save(oe);
        }

        // Invoke real dispatch worker logic on both orders
        dispatchService.dispatchOrder(o1.id());
        dispatchService.dispatchOrder(o2.id());

        long reserved = offerRepository.countByRiderIdAndStatusAndExpiresAtAfter(
                rider.getId(), OfferStatus.PENDING, Instant.now()
        );
        assertEquals(1L, reserved, "Rider capacity=1 must reserve at most 1 pending offer");
        assertTrue(offerRepository.findByOrderIdAndStatus(o1.id(), OfferStatus.PENDING).isPresent());
        assertTrue(offerRepository.findByOrderIdAndStatus(o2.id(), OfferStatus.PENDING).isEmpty());
    }

    @Test
    void lateOfferAcceptanceAfterExpiryIsRejected() {
        UUID custId = UUID.randomUUID();
        UserEntity cust = new UserEntity();
        cust.setId(custId);
        cust.setEmail("exp-cust@test.local");
        cust.setName("Exp Customer");
        cust.setPasswordHash("x");
        cust.setRole(UserRole.CUSTOMER);
        userRepository.save(cust);

        UUID restOwnerId = UUID.randomUUID();
        UserEntity restOwner = new UserEntity();
        restOwner.setId(restOwnerId);
        restOwner.setEmail("exp-rest@test.local");
        restOwner.setName("Exp Rest");
        restOwner.setPasswordHash("x");
        restOwner.setRole(UserRole.RESTAURANT);
        userRepository.save(restOwner);

        RestaurantEntity rest = new RestaurantEntity();
        rest.setId(UUID.randomUUID());
        rest.setOwnerUserId(restOwnerId);
        rest.setName("Exp Kitchen");
        rest.setLat(12.9716);
        rest.setLng(77.5946);
        rest.setZoneId("648:3879");
        restaurantRepository.save(rest);

        UUID riderUserId = UUID.randomUUID();
        UserEntity riderUser = new UserEntity();
        riderUser.setId(riderUserId);
        riderUser.setEmail("exp-rider@test.local");
        riderUser.setName("Exp Rider");
        riderUser.setPasswordHash("x");
        riderUser.setRole(UserRole.RIDER);
        userRepository.save(riderUser);

        RiderEntity rider = new RiderEntity();
        rider.setId(UUID.randomUUID());
        rider.setUserId(riderUserId);
        rider.setCapacity(2);
        rider.setOnline(true);
        rider.setLastSeenAt(Instant.now());
        riderRepository.save(rider);

        var o = orderService.createOrder(custId, "exp-1", rest.getId(), new BigDecimal("250.00"), List.of(), 12.98, 77.60).order();
        OrderEntity oe = orderRepository.findById(o.id()).orElseThrow();
        oe.setPaymentStatus(PaymentStatus.SUCCEEDED);
        oe.setStatus(OrderStatus.READY);
        orderRepository.save(oe);

        DispatchOfferEntity expiredOffer = new DispatchOfferEntity();
        expiredOffer.setId(UUID.randomUUID());
        expiredOffer.setOrderId(o.id());
        expiredOffer.setRiderId(rider.getId());
        expiredOffer.setStatus(OfferStatus.PENDING);
        expiredOffer.setExpiresAt(Instant.now().minusSeconds(5));
        offerRepository.save(expiredOffer);

        JwtPrincipal riderPrincipal = new JwtPrincipal(riderUserId, riderUser.getEmail(), UserRole.RIDER);
        AppException ex = assertThrows(AppException.class,
                () -> dispatchService.acceptOffer(rider.getId(), expiredOffer.getId(), riderPrincipal));
        assertEquals("OFFER_EXPIRED", ex.getCode());
    }

    @Test
    void concurrentIdempotentOrderCreationReturnsSameOrderId() throws Exception {
        UUID custId = UUID.randomUUID();
        UserEntity cust = new UserEntity();
        cust.setId(custId);
        cust.setEmail("idem-cust@test.local");
        cust.setName("Idem Customer");
        cust.setPasswordHash("x");
        cust.setRole(UserRole.CUSTOMER);
        userRepository.save(cust);

        UUID restOwnerId = UUID.randomUUID();
        UserEntity restOwner = new UserEntity();
        restOwner.setId(restOwnerId);
        restOwner.setEmail("idem-rest@test.local");
        restOwner.setName("Idem Rest");
        restOwner.setPasswordHash("x");
        restOwner.setRole(UserRole.RESTAURANT);
        userRepository.save(restOwner);

        RestaurantEntity rest = new RestaurantEntity();
        rest.setId(UUID.randomUUID());
        rest.setOwnerUserId(restOwnerId);
        rest.setName("Idem Kitchen");
        rest.setLat(12.9716);
        rest.setLng(77.5946);
        rest.setZoneId("648:3879");
        restaurantRepository.save(rest);

        int threads = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(1);
        List<Future<UUID>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                latch.await();
                return orderService.createOrder(
                        custId, "concurrent-idem-key", rest.getId(), new BigDecimal("300.00"), List.of(), 12.98, 77.60
                ).order().id();
            }));
        }
        latch.countDown();
        java.util.Set<UUID> ids = new java.util.HashSet<>();
        for (Future<UUID> f : futures) {
            ids.add(f.get());
        }
        pool.shutdown();

        assertEquals(1, ids.size(), "All concurrent idempotent requests must return the exact same order ID");
    }
}
