package com.tomato.live.dispatch;

import com.tomato.live.auth.RiderEntity;
import com.tomato.live.auth.RiderRepository;
import com.tomato.live.config.AppProperties;
import com.tomato.live.locations.LocationDtos;
import com.tomato.live.locations.RiderLocationService;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Asynchronous dispatch engine driven strictly by Redis Streams (`dispatch:orders`).
 * Never invoked inside an HTTP request thread.
 */
@Service
public class DispatchWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private static final DefaultRedisScript<List> POP_DUE_ZSET_SCRIPT = new DefaultRedisScript<>(
            "local items = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2])) " +
                    "if #items > 0 then redis.call('ZREM', KEYS[1], unpack(items)) end " +
                    "return items",
            List.class
    );

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            Long.class
    );

    private final AppProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final RiderLocationService locationService;
    private final DispatchQueueService queueService;
    private final OfferAcceptService offerAcceptService;
    private final BatchingScorer batchingScorer;
    private final SurgeService surgeService;
    private final TransactionTemplate transactionTemplate;
    private final JdbcTemplate jdbcTemplate;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final String consumerName = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    private volatile long lastDispatchActivityMs = System.currentTimeMillis();
    private volatile long lastDbSweepMs = 0L;
    private ExecutorService consumerExecutor;
    private ExecutorService workerPool;

    public DispatchWorker(AppProperties properties,
                          StringRedisTemplate redisTemplate,
                          OrderRepository orderRepository,
                          RiderRepository riderRepository,
                          DispatchOfferRepository offerRepository,
                          RiderLocationService locationService,
                          DispatchQueueService queueService,
                          OfferAcceptService offerAcceptService,
                          BatchingScorer batchingScorer,
                          SurgeService surgeService,
                          TransactionTemplate transactionTemplate,
                          JdbcTemplate jdbcTemplate) {
        this.properties = properties;
        this.redisTemplate = redisTemplate;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.locationService = locationService;
        this.queueService = queueService;
        this.offerAcceptService = offerAcceptService;
        this.batchingScorer = batchingScorer;
        this.surgeService = surgeService;
        this.transactionTemplate = transactionTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void start() {
        if (!properties.isWorkerEnabled()) {
            log.info("Dispatch worker disabled (app.mode={})", properties.getMode());
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        ensureConsumerGroup();
        workerPool = Executors.newFixedThreadPool(properties.getDispatch().getWorkerThreads());
        consumerExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "dispatch-stream-consumer");
            t.setDaemon(true);
            return t;
        });
        consumerExecutor.submit(this::consumeLoop);
        log.info("Started async DispatchWorker (consumer={}, threads={})",
                consumerName, properties.getDispatch().getWorkerThreads());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (consumerExecutor != null) consumerExecutor.shutdownNow();
        if (workerPool != null) workerPool.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 10;
    }

    private void ensureConsumerGroup() {
        try {
            redisTemplate.opsForStream().createGroup(
                    DispatchQueueService.DISPATCH_STREAM,
                    ReadOffset.from("0-0"),
                    DispatchQueueService.CONSUMER_GROUP
            );
        } catch (Exception e) {
            // BUSYGROUP means group already exists; safe to ignore.
            // If stream didn't exist yet on older drivers, initialize with a dummy/MKSTREAM via connection.
            try {
                redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Object>) conn -> {
                    try {
                        conn.streamCommands().xGroupCreate(
                                DispatchQueueService.DISPATCH_STREAM.getBytes(),
                                DispatchQueueService.CONSUMER_GROUP,
                                ReadOffset.from("0-0"),
                                true
                        );
                    } catch (Exception ignored) {}
                    return null;
                });
            } catch (Exception ignored) {}
        }
    }

    private void consumeLoop() {
        while (running.get()) {
            try {
                @SuppressWarnings("unchecked")
                List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                        Consumer.from(DispatchQueueService.CONSUMER_GROUP, consumerName),
                        StreamReadOptions.empty().count(20).block(Duration.ofMillis(1500)),
                        StreamOffset.create(DispatchQueueService.DISPATCH_STREAM, ReadOffset.lastConsumed())
                );

                if (records == null || records.isEmpty()) continue;

                for (MapRecord<String, Object, Object> rec : records) {
                    workerPool.submit(() -> {
                        try {
                            Object rawOrderId = rec.getValue().get("order_id");
                            if (rawOrderId != null) {
                                String idStr = (rawOrderId instanceof byte[] b)
                                        ? new String(b, java.nio.charset.StandardCharsets.UTF_8)
                                        : String.valueOf(rawOrderId);
                                dispatchOrder(UUID.fromString(idStr));
                            }
                        } catch (Exception e) {
                            log.error("Error processing dispatch stream record {}: {}", rec.getId(), e.getMessage());
                        } finally {
                            try {
                                redisTemplate.opsForStream().acknowledge(
                                        DispatchQueueService.DISPATCH_STREAM,
                                        DispatchQueueService.CONSUMER_GROUP,
                                        rec.getId()
                                );
                                redisTemplate.opsForStream().delete(
                                        DispatchQueueService.DISPATCH_STREAM,
                                        rec.getId()
                                );
                            } catch (Exception ignored) {}
                        }
                    });
                }
            } catch (Exception e) {
                if (!running.get()) break;
                log.warn("Dispatch stream consumer error (retrying): {}", e.getMessage());
                ensureConsumerGroup();
                try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    /**
     * Core asynchronous dispatch algorithm for a single READY order.
     */
    public void dispatchOrder(UUID orderId) {
        lastDispatchActivityMs = System.currentTimeMillis();
        String lockKey = "lock:dispatch:order:" + orderId;
        String lockToken = UUID.randomUUID().toString();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, lockToken, Duration.ofSeconds(5));
        if (!Boolean.TRUE.equals(acquired)) {
            return; // Another worker thread is actively dispatching this exact order
        }

        try {
            OrderEntity order = orderRepository.findById(orderId).orElse(null);
            if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
                return;
            }

            Instant now = Instant.now();
            // Load prior offers ONCE and check for an active PENDING offer in memory (saves 1 DB RTT)
            List<DispatchOfferEntity> priorOffers = offerRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
            Set<UUID> excludedRiders = new HashSet<>();
            for (DispatchOfferEntity o : priorOffers) {
                if (o.getStatus() == OfferStatus.PENDING && o.getExpiresAt().isAfter(now)) {
                    return; // Order already has an active pending offer
                }
                if (o.getStatus() == OfferStatus.EXPIRED || o.getStatus() == OfferStatus.DECLINED) {
                    excludedRiders.add(o.getRiderId());
                }
            }
            int nextAttempt = priorOffers.size() + 1;

            // Evaluate zone surge with short 3s in-memory cache (saves 6 WAN RTTs per order during bursts)
            SurgeService.ZoneSurgeInfo surge = surgeService.evaluateZoneCached(order.getPickupLat(), order.getPickupLng());
            List<Double> radii = buildSearchRadii(surge.surging());

            // Search expanding radii for ranked online eligible riders (batching loaded in 1 SQL query, zero N+1)
            List<CandidateChoice> ranked = findRankedCandidates(order, radii, excludedRiders);

            // If all nearby riders were excluded on earlier timeouts, allow a clean retry cycle
            if (ranked.isEmpty() && !excludedRiders.isEmpty()) {
                ranked = findRankedCandidates(order, radii, Set.of());
            }

            if (ranked.isEmpty()) {
                // All riders busy or offline -> schedule delayed retry
                queueService.scheduleRetry(orderId, properties.getDispatch().getRetryDelayMs());
                return;
            }

            // Try top candidates in-memory before falling back to retry (avoids 200ms sleep on concurrent fill)
            int maxTries = Math.min(ranked.size(), 5);
            for (int i = 0; i < maxTries; i++) {
                CandidateChoice choice = ranked.get(i);
                DispatchOfferEntity createdOffer = tryCreateOfferAtomically(orderId, choice, nextAttempt);
                if (createdOffer != null) {
                    queueService.scheduleOfferTimeout(createdOffer.getId(), createdOffer.getExpiresAt());
                    log.info("Offered order {} to rider {} (dist={}km, batched={}, attempt={}, surge={}x)",
                            orderId, choice.riderId(), choice.distanceKm(), choice.batched(), nextAttempt, surge.surgeMultiplier());
                    return;
                }
            }

            // All top candidates filled up concurrently -> brief delayed retry
            queueService.scheduleRetry(orderId, 200);
        } finally {
            try {
                redisTemplate.execute(UNLOCK_SCRIPT, List.of(lockKey), lockToken);
            } catch (Exception ignored) {}
        }
    }

    private record CandidateChoice(UUID riderId, double distanceKm, boolean batched, double score) {}

    private List<CandidateChoice> findRankedCandidates(OrderEntity order, List<Double> radii, Set<UUID> excludedRiders) {
        for (double radiusKm : radii) {
            List<LocationDtos.NearbyRider> nearby = locationService.findNearestOnlineRiders(
                    order.getPickupLat(), order.getPickupLng(), radiusKm, 500
            );
            if (nearby.isEmpty()) continue;

            List<UUID> candidateIds = nearby.stream()
                    .map(LocationDtos.NearbyRider::riderId)
                    .filter(id -> !excludedRiders.contains(id))
                    .toList();
            if (candidateIds.isEmpty()) continue;

            // Batch fetch capacity + active orders + in-flight pending offers for all nearby riders in 1 SQL query
            Map<UUID, RiderLoad> loadMap = loadRiderCapacities(candidateIds);

            // Batch fetch active READY orders ONCE for all eligible riders who already hold 1+ orders (eliminates N+1!)
            List<UUID> busyEligibleRiderIds = new ArrayList<>();
            for (UUID rid : candidateIds) {
                RiderLoad load = loadMap.get(rid);
                if (load != null && load.activeOrders() > 0 && load.activeOrders() + load.pendingOffers() < load.capacity()) {
                    busyEligibleRiderIds.add(rid);
                }
            }
            Map<UUID, List<OrderEntity>> activeReadyByRider = batchingScorer.loadActiveReadyOrdersByRider(busyEligibleRiderIds);

            List<CandidateChoice> candidates = new ArrayList<>();
            for (LocationDtos.NearbyRider nr : nearby) {
                if (excludedRiders.contains(nr.riderId())) continue;
                RiderLoad load = loadMap.get(nr.riderId());
                if (load == null) continue;

                // Prevent offer thundering herd: active + pending must be strictly < capacity
                if (load.activeOrders() + load.pendingOffers() >= load.capacity()) {
                    continue;
                }

                boolean isBatched = false;
                double score = nr.distanceKm();

                if (load.activeOrders() > 0) {
                    BatchingScorer.BatchEvaluation batchEval =
                            batchingScorer.evaluateWithOrders(activeReadyByRider.get(nr.riderId()), order);
                    isBatched = batchEval.batchable();
                    score += batchEval.scoreAdjustmentKm();
                } else {
                    // Slight preference for riders with 0 pending offers
                    score += load.pendingOffers() * 0.25;
                }

                candidates.add(new CandidateChoice(nr.riderId(), nr.distanceKm(), isBatched, score));
            }

            if (!candidates.isEmpty()) {
                candidates.sort(Comparator.comparingDouble(CandidateChoice::score));
                return candidates;
            }
        }
        return List.of();
    }

    private record RiderLoad(int capacity, int activeOrders, int pendingOffers) {}

    private Map<UUID, RiderLoad> loadRiderCapacities(List<UUID> riderIds) {
        if (riderIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(riderIds.size(), "?"));
        String sql = "SELECT r.id, r.capacity, r.active_orders_count, " +
                "(SELECT COUNT(*) FROM dispatch_offers o WHERE o.rider_id = r.id AND o.status = 'PENDING' AND o.expires_at > NOW()) AS pending_cnt " +
                "FROM riders r WHERE r.id IN (" + placeholders + ")";

        Map<UUID, RiderLoad> result = new HashMap<>();
        jdbcTemplate.query(sql, rs -> {
            UUID id = UUID.fromString(rs.getString("id"));
            result.put(id, new RiderLoad(
                    rs.getInt("capacity"),
                    rs.getInt("active_orders_count"),
                    rs.getInt("pending_cnt")
            ));
        }, riderIds.toArray());
        return result;
    }

    /**
     * Creates a PENDING offer inside a transaction using consistent lock order (orders -> riders),
     * protected by DB partial unique index `uq_offers_one_pending_per_order`.
     */
    private DispatchOfferEntity tryCreateOfferAtomically(UUID orderId, CandidateChoice choice, int attemptNumber) {
        try {
            return transactionTemplate.execute(tx -> {
                Instant now = Instant.now();

                // Lock order first, then rider (strict global order: orders -> riders)
                // uq_offers_one_pending_per_order enforces single active pending offer at DB level
                OrderEntity order = orderRepository.findByIdForUpdate(orderId).orElse(null);
                if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
                    return null;
                }

                RiderEntity rider = riderRepository.findByIdForUpdate(choice.riderId()).orElse(null);
                if (rider == null) return null;

                long pendingForRider = offerRepository.countActivePendingOffersForRider(rider.getId(), now);
                if (rider.getActiveOrdersCount() + pendingForRider >= rider.getCapacity()) {
                    return null; // Rider reached effective capacity concurrently
                }

                Instant expiresAt = now.plusSeconds(properties.getDispatch().getOfferTimeoutSeconds());
                DispatchOfferEntity offer = new DispatchOfferEntity();
                offer.setId(UUID.randomUUID());
                offer.setOrderId(orderId);
                offer.setRiderId(rider.getId());
                offer.setStatus(OfferStatus.PENDING);
                offer.setAttemptNumber(attemptNumber);
                offer.setDistanceKm(choice.distanceKm());
                offer.setBatched(choice.batched());
                offer.setExpiresAt(expiresAt);
                offer.setCreatedAt(now);

                return offerRepository.saveAndFlush(offer);
            });
        } catch (DataIntegrityViolationException ex) {
            // uq_offers_one_pending_per_order prevented a duplicate pending offer
            return null;
        }
    }

    private List<Double> buildSearchRadii(boolean surging) {
        List<Double> configured = properties.getDispatch().getRadiiKm();
        if (!surging || configured.size() <= 1) {
            return configured;
        }
        // Under surge, immediately start with wider radius so waiting orders match faster
        return configured.subList(1, configured.size());
    }

    /**
     * Sub-second ZSET poller for 30s offer timeouts and delayed retries.
     * Uses an atomic Lua script so multiple worker instances never double-pop an entry.
     */
    @Scheduled(fixedDelay = 500)
    public void processDueTimers() {
        if (!properties.isWorkerEnabled() || !running.get()) return;
        String nowMs = String.valueOf(Instant.now().toEpochMilli());

        // 1. Pop expired offers
        @SuppressWarnings("unchecked")
        List<Object> expiredOfferIds = redisTemplate.execute(
                POP_DUE_ZSET_SCRIPT,
                List.of(DispatchQueueService.OFFER_TIMEOUT_ZSET),
                nowMs, "50"
        );
        if (expiredOfferIds != null) {
            for (Object rawId : expiredOfferIds) {
                try {
                    String idStr = (rawId instanceof byte[] b)
                            ? new String(b, java.nio.charset.StandardCharsets.UTF_8)
                            : String.valueOf(rawId);
                    UUID offerId = UUID.fromString(idStr);
                    if (workerPool != null) {
                        workerPool.submit(() -> offerAcceptService.expireOfferIfPending(offerId));
                    } else {
                        offerAcceptService.expireOfferIfPending(offerId);
                    }
                } catch (Exception e) {
                    log.warn("Error handling offer timeout {}: {}", rawId, e.getMessage());
                }
            }
        }

        // 2. Pop delayed order dispatch retries
        @SuppressWarnings("unchecked")
        List<Object> retryOrderIds = redisTemplate.execute(
                POP_DUE_ZSET_SCRIPT,
                List.of(DispatchQueueService.RETRY_ORDERS_ZSET),
                nowMs, "50"
        );
        if (retryOrderIds != null) {
            for (Object rawOrderId : retryOrderIds) {
                try {
                    String idStr = (rawOrderId instanceof byte[] b)
                            ? new String(b, java.nio.charset.StandardCharsets.UTF_8)
                            : String.valueOf(rawOrderId);
                    queueService.enqueueDispatch(UUID.fromString(idStr), "retry_timer");
                } catch (Exception ignored) {}
            }
        }
    }

    /**
     * PostgreSQL safety sweep every 10s: recovers any expired PENDING offers or stranded READY
     * orders even if Redis restarted or a worker crashed mid-flight.
     */
    @Scheduled(fixedDelay = 10000)
    public void databaseSafetySweep() {
        if (!properties.isWorkerEnabled() || !running.get()) return;
        long nowMs = System.currentTimeMillis();
        // When completely idle for >3 min with 0 pending Redis timers, throttle DB sweep to every 30 min
        // so serverless Postgres (e.g. Neon free tier) can auto-suspend and preserve monthly CU-hours.
        if (nowMs - lastDispatchActivityMs > 180_000L && nowMs - lastDbSweepMs < 1_800_000L) {
            try {
                Long pendingTimers = redisTemplate.opsForZSet().zCard(DispatchQueueService.OFFER_TIMEOUT_ZSET);
                Long pendingRetries = redisTemplate.opsForZSet().zCard(DispatchQueueService.RETRY_ORDERS_ZSET);
                if ((pendingTimers == null || pendingTimers == 0L) && (pendingRetries == null || pendingRetries == 0L)) {
                    return;
                }
            } catch (Exception ignored) {}
        }
        lastDbSweepMs = nowMs;
        try {
            Instant now = Instant.now();
            List<UUID> expired = offerRepository.findExpiredPendingOfferIds(now);
            for (UUID offerId : expired) {
                lastDispatchActivityMs = nowMs;
                offerAcceptService.expireOfferIfPending(offerId);
            }

            // Recover any stranded READY unassigned orders without an active pending offer
            Instant strandedCutoff = now.minusSeconds(3);
            List<OrderEntity> readyUnassigned = orderRepository.findReadyUnassignedOrders();
            for (OrderEntity order : readyUnassigned) {
                if (order.getReadyAt() != null && order.getReadyAt().isAfter(strandedCutoff)) {
                    continue;
                }
                if (offerRepository.findActivePendingOfferForOrder(order.getId(), now).isEmpty()) {
                    Double scheduledRetry = redisTemplate.opsForZSet()
                            .score(DispatchQueueService.RETRY_ORDERS_ZSET, order.getId().toString());
                    if (scheduledRetry == null) {
                        lastDispatchActivityMs = nowMs;
                        queueService.enqueueDispatch(order.getId(), "safety_sweep");
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Database safety sweep encountered error: {}", e.getMessage());
        }
    }
}
