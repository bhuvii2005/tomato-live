package com.tomato.live.dispatch;

import com.tomato.live.locations.RiderLocationService;
import com.tomato.live.orders.OrderDomainEvents;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Manages the Redis Streams dispatch queue (`dispatch:orders`),
 * delayed offer-timeout ZSET (`dispatch:offer_timeouts`),
 * and delayed retry ZSET (`dispatch:retry_orders`).
 */
@Service
public class DispatchQueueService {

    private static final Logger log = LoggerFactory.getLogger(DispatchQueueService.class);

    public static final String DISPATCH_STREAM = "dispatch:orders";
    public static final String CONSUMER_GROUP = "dispatch-workers";
    public static final String OFFER_TIMEOUT_ZSET = "dispatch:offer_timeouts";
    public static final String RETRY_ORDERS_ZSET = "dispatch:retry_orders";

    private final StringRedisTemplate redisTemplate;
    private final RiderLocationService locationService;
    private final OrderRepository orderRepository;

    public DispatchQueueService(StringRedisTemplate redisTemplate,
                                RiderLocationService locationService,
                                OrderRepository orderRepository) {
        this.redisTemplate = redisTemplate;
        this.locationService = locationService;
        this.orderRepository = orderRepository;
    }

    /**
     * Fires strictly AFTER the READY status transaction commits in PostgreSQL.
     * Dispatch NEVER executes inside the HTTP request thread.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderReady(OrderDomainEvents.OrderReadyEvent event) {
        enqueueDispatch(event.orderId(), "order_ready");
    }

    /**
     * Fires AFTER DELIVERED or CANCELLED commits: untracks rider's active order in Redis
     * and wakes up any waiting unassigned READY orders immediately.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRiderReleased(OrderDomainEvents.OrderRiderReleasedEvent event) {
        locationService.untrackActiveOrderForRider(event.riderId(), event.orderId());
        // Wake up oldest waiting READY orders so freed rider capacity is utilized within milliseconds
        List<OrderEntity> waiting = orderRepository.findTop5ByStatusAndRiderIdIsNullOrderByReadyAtAsc(
                com.tomato.live.orders.OrderStatus.READY
        );
        for (OrderEntity order : waiting) {
            redisTemplate.opsForZSet().remove(RETRY_ORDERS_ZSET, order.getId().toString());
            enqueueDispatch(order.getId(), "capacity_freed");
        }
    }

    public void enqueueDispatch(UUID orderId, String trigger) {
        Map<String, String> payload = Map.of(
                "order_id", orderId.toString(),
                "trigger", trigger,
                "enqueued_at", String.valueOf(Instant.now().toEpochMilli())
        );
        MapRecord<String, String, String> record = StreamRecords.string(payload).withStreamKey(DISPATCH_STREAM);
        redisTemplate.opsForStream().add(record);
        log.debug("Enqueued dispatch job for order {} (trigger={})", orderId, trigger);
    }

    public void scheduleOfferTimeout(UUID offerId, Instant expiresAt) {
        redisTemplate.opsForZSet().add(OFFER_TIMEOUT_ZSET, offerId.toString(), expiresAt.toEpochMilli());
    }

    public void cancelOfferTimeout(UUID offerId) {
        redisTemplate.opsForZSet().remove(OFFER_TIMEOUT_ZSET, offerId.toString());
    }

    public void scheduleRetry(UUID orderId, long delayMs) {
        long retryAtMs = Instant.now().toEpochMilli() + delayMs;
        redisTemplate.opsForZSet().add(RETRY_ORDERS_ZSET, orderId.toString(), retryAtMs);
    }
}
