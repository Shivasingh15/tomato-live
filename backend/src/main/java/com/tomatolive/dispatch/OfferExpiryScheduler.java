package com.tomatolive.dispatch;

import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderService;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

@Component
public class OfferExpiryScheduler {

    private final StringRedisTemplate redisTemplate;
    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final DispatchService dispatchService;
    private final OrderService orderService;
    private final TransactionTemplate transactionTemplate;

    public OfferExpiryScheduler(
            StringRedisTemplate redisTemplate,
            DispatchOfferRepository offerRepository,
            OrderRepository orderRepository,
            DispatchService dispatchService,
            OrderService orderService,
            TransactionTemplate transactionTemplate) {
        this.redisTemplate = redisTemplate;
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.dispatchService = dispatchService;
        this.orderService = orderService;
        this.transactionTemplate = transactionTemplate;
    }

    @Scheduled(fixedDelay = 1000)
    public void sweepExpiredOffers() {
        long nowMs = System.currentTimeMillis();
        Set<String> expiredOfferIds;
        try {
            expiredOfferIds = redisTemplate.opsForZSet().rangeByScore(DispatchService.OFFER_EXPIRATIONS_ZSET, 0, nowMs);
        } catch (Exception e) {
            return;
        }
        if (expiredOfferIds == null || expiredOfferIds.isEmpty()) {
            return;
        }

        for (String offerIdStr : expiredOfferIds) {
            try {
                redisTemplate.opsForZSet().remove(DispatchService.OFFER_EXPIRATIONS_ZSET, offerIdStr);
                UUID offerId = UUID.fromString(offerIdStr);

                // Commit DB expiration BEFORE enqueuing retry so the worker never sees the old PENDING offer
                UUID orderToRetry = transactionTemplate.execute(status -> {
                    DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId).orElse(null);
                    if (offer != null && offer.getStatus() == OfferStatus.PENDING) {
                        offer.setStatus(OfferStatus.EXPIRED);
                        offer.setRespondedAt(Instant.now());
                        offerRepository.save(offer);

                        dispatchService.excludeRider(offer.getOrderId(), offer.getRiderId());
                        orderRepository.findById(offer.getOrderId()).ifPresent(order -> {
                            if (order.getAssignedRiderId() == null) {
                                order.setDelayReason("OFFER_TIMEOUT_RETRY");
                                orderRepository.save(order);
                            }
                        });
                        orderService.recordEvent(offer.getOrderId(), "OFFER_EXPIRED", Map.of(
                                "offerId", offerId.toString(),
                                "riderId", offer.getRiderId().toString()
                        ));
                        return offer.getOrderId();
                    }
                    return null;
                });

                if (orderToRetry != null) {
                    orderService.enqueueOrderForDispatch(orderToRetry);
                }
            } catch (Exception ignored) {
            }
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void sweepDelayedRetries() {
        // Recover any DB-expired PENDING offers even if Redis lost offer:expirations
        try {
            List<DispatchOfferEntity> dbExpired = offerRepository.findByStatusAndExpiresAtBefore(
                    OfferStatus.PENDING, Instant.now()
            );
            for (DispatchOfferEntity stale : dbExpired) {
                UUID orderToRetry = transactionTemplate.execute(status -> {
                    DispatchOfferEntity locked = offerRepository.findByIdForUpdate(stale.getId()).orElse(null);
                    if (locked != null && locked.getStatus() == OfferStatus.PENDING) {
                        locked.setStatus(OfferStatus.EXPIRED);
                        locked.setRespondedAt(Instant.now());
                        offerRepository.save(locked);
                        dispatchService.excludeRider(locked.getOrderId(), locked.getRiderId());
                        return locked.getOrderId();
                    }
                    return null;
                });
                if (orderToRetry != null) {
                    orderService.enqueueOrderForDispatch(orderToRetry);
                }
            }
        } catch (Exception ignored) {
        }

        long nowMs = System.currentTimeMillis();
        try {
            Set<String> dueOrders = redisTemplate.opsForZSet().rangeByScore(DispatchService.DISPATCH_RETRY_ZSET, 0, nowMs);
            if (dueOrders == null || dueOrders.isEmpty()) return;
            for (String orderIdStr : dueOrders) {
                redisTemplate.opsForZSet().remove(DispatchService.DISPATCH_RETRY_ZSET, orderIdStr);
                orderService.enqueueOrderForDispatch(UUID.fromString(orderIdStr));
            }
        } catch (Exception ignored) {
        }
    }
}
