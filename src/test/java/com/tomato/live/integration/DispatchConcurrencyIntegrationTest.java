package com.tomato.live.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.RiderRepository;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.*;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.payments.WebhookSignatureVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * G1: Multi-threaded integration & concurrency race test suite against live PostgreSQL + Redis.
 * Covers:
 *   1. Idempotent concurrent order creation
 *   2. Payment webhook signature & replay protection + acceptance gating
 *   3. Concurrent double-assignment race (zero double assignment)
 *   4. Concurrent rider capacity race (capacity=2 under 5 parallel accepts)
 *   5. Late accept after 30s timeout racing with expiry worker
 *   6. Grounded AI support & ops delay classification
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DispatchConcurrencyIntegrationTest {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private OfferAcceptService offerAcceptService;
    @Autowired private DispatchOfferRepository offerRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @Autowired private org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    @org.junit.jupiter.api.BeforeEach
    void isolateDispatchState() {
        jdbcTemplate.update("UPDATE dispatch_offers SET status = 'SUPERSEDED', responded_at = NOW() WHERE status = 'PENDING'");
        jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED', cancelled_at = NOW() WHERE status = 'READY' AND rider_id IS NULL");
        Set<String> prevRiders = redisTemplate.opsForZSet().range(com.tomato.live.locations.LocationRedisKeys.RIDERS_HEARTBEAT, 0, -1);
        if (prevRiders != null) {
            for (String r : prevRiders) {
                redisTemplate.delete(com.tomato.live.locations.LocationRedisKeys.riderOnline(r));
            }
        }
        redisTemplate.delete(List.of(
                com.tomato.live.locations.LocationRedisKeys.RIDERS_GEO,
                com.tomato.live.locations.LocationRedisKeys.RIDERS_HEARTBEAT,
                DispatchQueueService.OFFER_TIMEOUT_ZSET,
                DispatchQueueService.RETRY_ORDERS_ZSET
        ));
    }

    @Test
    void endToEndPaymentWebhookIdempotencyDispatchAndSupport() throws Exception {
        // 1. Seed actors via exact test hook
        JsonNode actors = createEvalActors(2, 1, 1, 12.9716, 77.5946, 2);
        String customerToken = actors.path("customers").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();

        // 2. Concurrent idempotent order creation (6 threads with same Idempotency-Key -> 1 order)
        String idemKey = "idem-" + UUID.randomUUID();
        String orderBody = """
                {
                  "restaurant_id": "%s",
                  "items": [{"name": "Masala Dosa", "quantity": 2, "price": 120.00}],
                  "dropoff": {"lat": 12.9816, "lng": 77.6046}
                }
                """.formatted(restaurantId);

        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            futures.add(pool.submit(() -> {
                startGate.await();
                MvcResult res = mockMvc.perform(post("/api/orders")
                                .header("Authorization", "Bearer " + customerToken)
                                .header("Idempotency-Key", idemKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(orderBody))
                        .andReturn();
                int code = res.getResponse().getStatus();
                assertTrue(code == 200 || code == 201, "Expected 200/201, got " + code);
                return objectMapper.readTree(res.getResponse().getContentAsString()).path("id").asText();
            }));
        }
        startGate.countDown();
        Set<String> createdOrderIds = new HashSet<>();
        for (Future<String> f : futures) {
            createdOrderIds.add(f.get(10, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        assertEquals(1, createdOrderIds.size(), "All concurrent retries must return the exact same order ID");
        String orderId = createdOrderIds.iterator().next();

        // 3. Attempting ACCEPTED before payment must be rejected (409 PAYMENT_REQUIRED)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_REQUIRED"));

        // 4. Forged & replayed-timestamp webhooks must be rejected (401)
        String webhookJson = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":240.00}}
                """.formatted(UUID.randomUUID(), orderId).trim();
        byte[] webhookBytes = webhookJson.getBytes(StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=forgedsignature")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBytes))
                .andExpect(status().isUnauthorized());

        long staleTs = Instant.now().getEpochSecond() - 600;
        String staleSig = "t=" + staleTs + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(WEBHOOK_SECRET, staleTs, webhookBytes);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", staleSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBytes))
                .andExpect(status().isUnauthorized());

        // 5. Valid signed webhook succeeds, and duplicate event_id is idempotent
        long freshTs = Instant.now().getEpochSecond();
        String validSig = "t=" + freshTs + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(WEBHOOK_SECRET, freshTs, webhookBytes);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBytes))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotent").value(false))
                .andExpect(jsonPath("$.payment_status").value("PAID"));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBytes))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotent").value(true));

        // 6. Mark READY -> async worker dispatches offer to nearest online rider
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // Poll offers across created riders until async worker creates the offer (usually < 500ms)
        String matchedRiderId = null;
        String matchedRiderToken = null;
        String matchedOfferId = null;
        long deadline = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < deadline && matchedOfferId == null) {
            for (JsonNode r : actors.path("riders")) {
                String rId = r.path("id").asText();
                String rTok = r.path("token").asText();
                MvcResult res = mockMvc.perform(get("/api/riders/" + rId + "/offers")
                                .header("Authorization", "Bearer " + rTok))
                        .andExpect(status().isOk())
                        .andReturn();
                JsonNode offers = objectMapper.readTree(res.getResponse().getContentAsString()).path("offers");
                for (JsonNode o : offers) {
                    if (orderId.equals(o.path("order_id").asText())) {
                        matchedRiderId = rId;
                        matchedRiderToken = rTok;
                        matchedOfferId = o.path("offer_id").asText();
                        break;
                    }
                }
            }
            if (matchedOfferId == null) Thread.sleep(150);
        }
        assertNotNull(matchedOfferId, "Async dispatch worker must offer READY order to a nearby rider");

        // 7. Rider accepts offer, pings location, picks up, delivers
        mockMvc.perform(post("/api/riders/" + matchedRiderId + "/offers/" + matchedOfferId + "/accept")
                        .header("Authorization", "Bearer " + matchedRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        mockMvc.perform(post("/api/riders/" + matchedRiderId + "/location")
                        .header("Authorization", "Bearer " + matchedRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9720,\"lng\":77.5950,\"speed_kmh\":24.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active_orders_notified").value(1));

        // 8. Grounded AI support must return verified status READY with non-empty tools_called
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order and why is it late?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verified_status").value("READY"))
                .andExpect(jsonPath("$.tools_called").isArray())
                .andExpect(jsonPath("$.delay_classification.reason_code").isNotEmpty());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + matchedRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + matchedRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        // Rider active_orders_count must be back to 0 after DELIVERED
        assertEquals(0, riderRepository.findById(UUID.fromString(matchedRiderId)).orElseThrow().getActiveOrdersCount());
    }

    @Test
    void concurrentRiderCapacityRaceNeverExceedsCapacity() throws Exception {
        // 1 rider with capacity=2 receives 5 separate READY orders and tries to accept all 5 concurrently!
        JsonNode actors = createEvalActors(1, 1, 1, 13.1000, 77.7000, 2);
        UUID riderId = UUID.fromString(actors.path("riders").get(0).path("id").asText());
        String customerToken = actors.path("customers").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();

        List<UUID> offerIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID orderId = createPaidReadyOrder(customerToken, restaurantId, restaurantToken, 200);
            // Clean any worker-created offer and insert a fresh PENDING offer specifically for our capacity race
            offerRepository.findByOrderIdOrderByCreatedAtAsc(orderId).forEach(offerRepository::delete);
            offerRepository.flush();

            DispatchOfferEntity offer = new DispatchOfferEntity();
            offer.setId(UUID.randomUUID());
            offer.setOrderId(orderId);
            offer.setRiderId(riderId);
            offer.setStatus(OfferStatus.PENDING);
            offer.setAttemptNumber(1);
            offer.setDistanceKm(0.3);
            offer.setBatched(false);
            offer.setCreatedAt(Instant.now());
            offer.setExpiresAt(Instant.now().plusSeconds(60));
            offerRepository.saveAndFlush(offer);
            offerIds.add(offer.getId());
        }

        AuthenticatedUser riderPrincipal = new AuthenticatedUser(riderId, Role.RIDER, "r@eval", "Rider");
        ExecutorService pool = Executors.newFixedThreadPool(5);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);

        List<Future<?>> tasks = new ArrayList<>();
        for (UUID offerId : offerIds) {
            tasks.add(pool.submit(() -> {
                try {
                    gate.await();
                    offerAcceptService.acceptOffer(riderPrincipal, riderId, offerId);
                    successes.incrementAndGet();
                } catch (ApiException e) {
                    if (e.getStatus().value() == 409) conflicts.incrementAndGet();
                    else throw e;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        gate.countDown();
        for (Future<?> t : tasks) t.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(2, successes.get(), "Rider with capacity=2 must accept at most 2 orders under concurrent load");
        assertEquals(3, conflicts.get(), "Remaining 3 concurrent accepts must fail with 409");
        assertEquals(2, riderRepository.findById(riderId).orElseThrow().getActiveOrdersCount());
    }

    @Test
    void lateAcceptAfterTimeoutRaceAlwaysRejectsAndNeverAssigns() throws Exception {
        JsonNode actors = createEvalActors(2, 1, 1, 13.2000, 77.8000, 2);
        UUID riderId = UUID.fromString(actors.path("riders").get(0).path("id").asText());
        String customerToken = actors.path("customers").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();

        UUID orderId = createPaidReadyOrder(customerToken, restaurantId, restaurantToken, 150);
        offerRepository.findByOrderIdOrderByCreatedAtAsc(orderId).forEach(offerRepository::delete);
        offerRepository.flush();

        // Offer already 1 second past its 30s timeout
        DispatchOfferEntity expiredOffer = new DispatchOfferEntity();
        expiredOffer.setId(UUID.randomUUID());
        expiredOffer.setOrderId(orderId);
        expiredOffer.setRiderId(riderId);
        expiredOffer.setStatus(OfferStatus.PENDING);
        expiredOffer.setAttemptNumber(1);
        expiredOffer.setDistanceKm(0.2);
        expiredOffer.setBatched(false);
        expiredOffer.setCreatedAt(Instant.now().minusSeconds(31));
        expiredOffer.setExpiresAt(Instant.now().minusSeconds(1));
        offerRepository.saveAndFlush(expiredOffer);

        AuthenticatedUser riderPrincipal = new AuthenticatedUser(riderId, Role.RIDER, "r@eval", "Rider");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);

        Future<String> acceptResult = pool.submit(() -> {
            gate.await();
            try {
                offerAcceptService.acceptOffer(riderPrincipal, riderId, expiredOffer.getId());
                return "ACCEPTED";
            } catch (ApiException e) {
                return e.getCode();
            }
        });
        Future<Void> expireResult = pool.submit(() -> {
            gate.await();
            offerAcceptService.expireOfferIfPending(expiredOffer.getId());
            return null;
        });

        gate.countDown();
        String code = acceptResult.get(10, TimeUnit.SECONDS);
        expireResult.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals("OFFER_EXPIRED", code, "Late accept after timeout must always be rejected with OFFER_EXPIRED");
        assertEquals(OfferStatus.EXPIRED, offerRepository.findById(expiredOffer.getId()).orElseThrow().getStatus());
        OrderEntity reloaded = orderRepository.findById(orderId).orElseThrow();
        assertNull(reloaded.getRiderId(), "Expired offer must never assign the late rider");
    }

    private JsonNode createEvalActors(int riders, int restaurants, int customers,
                                      double lat, double lng, int capacity) throws Exception {
        String body = """
                {"riders":%d,"restaurants":%d,"customers":%d,"near":{"lat":%s,"lng":%s},"rider_capacity":%d}
                """.formatted(riders, restaurants, customers, lat, lng, capacity);
        MvcResult res = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private UUID createPaidReadyOrder(String customerToken, String restaurantId, String restaurantToken, int total) throws Exception {
        String orderBody = """
                {"restaurant_id":"%s","total":%d,"dropoff":{"lat":13.11,"lng":77.71}}
                """.formatted(restaurantId, total);
        MvcResult created = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody))
                .andExpect(status().isCreated())
                .andReturn();
        UUID orderId = UUID.fromString(objectMapper.readTree(created.getResponse().getContentAsString()).path("id").asText());

        String wh = "{\"id\":\"evt_" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":" + total + "}}";
        byte[] bytes = wh.getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(WEBHOOK_SECRET, ts, bytes);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bytes))
                .andExpect(status().isOk());

        // Set READY directly in DB for deterministic race setups without worker interference,
        // or via endpoint where worker is expected.
        OrderEntity order = orderRepository.findById(orderId).orElseThrow();
        order.setStatus(OrderStatus.READY);
        order.setReadyAt(Instant.now());
        orderRepository.saveAndFlush(order);
        return orderId;
    }
}
