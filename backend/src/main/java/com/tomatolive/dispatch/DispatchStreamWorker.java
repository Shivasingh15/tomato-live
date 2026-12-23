package com.tomatolive.dispatch;

import com.tomatolive.order.OrderEntity;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class DispatchStreamWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchStreamWorker.class);
    private static final String GROUP_NAME = "dispatch-workers";
    private static final String CONSUMER_NAME = "worker-" + UUID.randomUUID().toString().substring(0, 8);

    private final StringRedisTemplate redisTemplate;
    private final DispatchService dispatchService;
    private final OrderRepository orderRepository;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(true);

    public DispatchStreamWorker(
            StringRedisTemplate redisTemplate,
            DispatchService dispatchService,
            OrderRepository orderRepository) {
        this.redisTemplate = redisTemplate;
        this.dispatchService = dispatchService;
        this.orderRepository = orderRepository;
    }

    @PostConstruct
    public void start() {
        executor.submit(this::consumeLoop);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        executor.shutdownNow();
    }

    private void ensureGroupExists() {
        try {
            redisTemplate.opsForStream().createGroup(OrderService.DISPATCH_STREAM, ReadOffset.from("0"), GROUP_NAME);
        } catch (Exception e) {
            // Group already exists or stream not yet created
        }
    }

    private void consumeLoop() {
        ensureGroupExists();
        int loopCount = 0;
        while (running.get()) {
            try {
                if (++loopCount % 30 == 0) {
                    recoverStalePendingMessages();
                }

                @SuppressWarnings("unchecked")
                List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                        Consumer.from(GROUP_NAME, CONSUMER_NAME),
                        StreamReadOptions.empty().count(20).block(Duration.ofMillis(500)),
                        StreamOffset.create(OrderService.DISPATCH_STREAM, ReadOffset.lastConsumed())
                );
                if (records == null || records.isEmpty()) {
                    continue;
                }

                // Surge-aware dispatch priority: process higher surgeMultiplier orders first
                List<MapRecord<String, Object, Object>> prioritized = records.stream()
                        .sorted(Comparator.comparing(this::surgeScoreForRecord).reversed())
                        .toList();

                for (MapRecord<String, Object, Object> record : prioritized) {
                    processRecord(record);
                }
            } catch (Exception e) {
                if (running.get()) {
                    try {
                        Thread.sleep(1000);
                        ensureGroupExists();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    private void recoverStalePendingMessages() {
        try {
            PendingMessages pending = redisTemplate.opsForStream().pending(
                    OrderService.DISPATCH_STREAM, GROUP_NAME, Range.unbounded(), 20L
            );
            if (pending == null || pending.isEmpty()) {
                return;
            }
            for (PendingMessage pm : pending) {
                if (pm.getElapsedTimeSinceLastDelivery().toSeconds() >= 10) {
                    List<MapRecord<String, Object, Object>> claimed = redisTemplate.opsForStream().claim(
                            OrderService.DISPATCH_STREAM,
                            GROUP_NAME,
                            CONSUMER_NAME,
                            Duration.ofSeconds(10),
                            pm.getId()
                    );
                    if (claimed != null) {
                        for (MapRecord<String, Object, Object> record : claimed) {
                            processRecord(record);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void processRecord(MapRecord<String, Object, Object> record) {
        try {
            Object rawOrderId = record.getValue().get("orderId");
            if (rawOrderId != null) {
                dispatchService.dispatchOrder(UUID.fromString(rawOrderId.toString()));
            }
            redisTemplate.opsForStream().acknowledge(OrderService.DISPATCH_STREAM, GROUP_NAME, record.getId());
        } catch (Exception ex) {
            log.warn("Dispatch failed for record {}: {}", record.getId(), ex.getMessage());
        }
    }

    private BigDecimal surgeScoreForRecord(MapRecord<String, Object, Object> record) {
        try {
            Object raw = record.getValue().get("orderId");
            if (raw != null) {
                return orderRepository.findById(UUID.fromString(raw.toString()))
                        .map(OrderEntity::getSurgeMultiplier)
                        .orElse(BigDecimal.ONE);
            }
        } catch (Exception ignored) {
        }
        return BigDecimal.ONE;
    }
}
