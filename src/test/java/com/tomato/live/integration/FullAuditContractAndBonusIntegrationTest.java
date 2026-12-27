package com.tomato.live.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.RiderRepository;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.*;
import com.tomato.live.locations.LocationRedisKeys;
import com.tomato.live.locations.RiderLocationService;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.payments.WebhookSignatureVerifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Competition-grade end-to-end HTTP integration test suite running against a real embedded Tomcat port,
 * live PostgreSQL, and live Redis.
 *
 * Verifies:
 *   1. Real HTTP SSE streaming (/api/orders/:id/track) + dynamic decreasing ETA + clean close without 401/403
 *   2. 60-second rider offline detection (both instant TTL expiry and background sweeper eviction)
 *   3. Offer timeout automatic fallback to the 2nd nearest rider + late accept 409 rejection
 *   4. Concurrent double-accept race across two riders/threads on the same order
 *   5. All 3 Bonus features: Route Batching (batch_group_id), Surge-Aware Assignment (/api/ops/surge), Rate Limiting (429 + headers)
 *   6. Full contract & edge-case checks (/docs, /health, eval flag 404 gate, flexible order payloads, idempotency conflict 409,
 *      both payment-webhook-auto-accept and explicit-restaurant-accept flows, AI support auth/resolution, consistent error envelope)
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.dispatch.offer-timeout-seconds=2",
                "app.dispatch.retry-delay-ms=400"
        }
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FullAuditContractAndBonusIntegrationTest {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @LocalServerPort
    private int port;

    @Autowired private ObjectMapper objectMapper;
    @Autowired private AppProperties appProperties;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private RiderLocationService riderLocationService;
    @Autowired private OfferAcceptService offerAcceptService;
    @Autowired private DispatchOfferRepository offerRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private RiderRepository riderRepository;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @org.junit.jupiter.api.BeforeEach
    void isolateGeoIndex() {
        // Clear leftover unassigned READY orders and online riders from prior test runs so clusters stay isolated
        jdbcTemplate.update("UPDATE dispatch_offers SET status = 'SUPERSEDED', responded_at = NOW() WHERE status = 'PENDING'");
        jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED', cancelled_at = NOW() WHERE status = 'READY' AND rider_id IS NULL");
        Set<String> prevRiders = redisTemplate.opsForZSet().range(LocationRedisKeys.RIDERS_HEARTBEAT, 0, -1);
        if (prevRiders != null && !prevRiders.isEmpty()) {
            for (String r : prevRiders) {
                redisTemplate.delete(LocationRedisKeys.riderOnline(r));
            }
        }
        redisTemplate.delete(List.of(
                LocationRedisKeys.RIDERS_GEO,
                LocationRedisKeys.RIDERS_HEARTBEAT,
                DispatchQueueService.OFFER_TIMEOUT_ZSET,
                DispatchQueueService.RETRY_ORDERS_ZSET
        ));
    }

    @AfterEach
    void restoreDefaults() {
        appProperties.getEval().setEnabled(true);
        appProperties.getRateLimit().setEnabled(true);
        appProperties.getRateLimit().setSupportRequestsPerMinute(300);
        appProperties.getRateLimit().setDefaultRequestsPerMinute(3000);
    }

    @Test
    void healthAndSwaggerDocsLoadCleanlyWithoutAuth() throws Exception {
        HttpResponse<String> health = sendJson("GET", "/health", null, null, null);
        assertEquals(200, health.statusCode());
        JsonNode healthBody = objectMapper.readTree(health.body());
        assertEquals("ok", healthBody.path("status").asText());
        assertEquals("ok", healthBody.path("postgres").asText());
        assertEquals("ok", healthBody.path("redis").asText());

        HttpResponse<String> root = sendJson("GET", "/", null, null, null);
        assertEquals(200, root.statusCode(), "Root / should redirect cleanly to /docs Swagger UI");
        assertTrue(root.body().contains("swagger-ui"), "Root redirect should serve Swagger UI HTML");

        HttpResponse<String> demoLogin = sendJson("POST", "/api/auth/login", null,
                "{\"email\":\"customer@tomato.live\",\"password\":\"Password123!\"}", null);
        assertEquals(200, demoLogin.statusCode(), "Seeded demo login must succeed out of the box");
        assertFalse(objectMapper.readTree(demoLogin.body()).path("token").asText().isBlank());

        HttpResponse<String> docs = sendJson("GET", "/docs", null, null, null);
        assertEquals(200, docs.statusCode(), "Swagger UI at /docs must load with 200 after redirect");
        assertTrue(docs.body().contains("swagger-ui"), "Swagger UI HTML should be served");

        HttpResponse<String> openApi = sendJson("GET", "/api-docs", null, null, null);
        assertEquals(200, openApi.statusCode());
        JsonNode spec = objectMapper.readTree(openApi.body());
        assertTrue(spec.path("paths").has("/api/orders"));
        assertTrue(spec.path("paths").has("/api/payments/webhook"));
    }

    @Test
    void realHttpSseTrackingStreamsSnapshotRiderAssignedUpdatingEtaAndClosesCleanly() throws Exception {
        // Use an isolated coordinate cluster so no other test's riders interfere
        double baseLat = 14.5000;
        double baseLng = 75.5000;
        JsonNode actors = createActors(1, 1, 1, baseLat, baseLng, 2);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        // Position rider near restaurant
        sendJson("POST", "/api/riders/" + riderId + "/location", riderToken,
                "{\"lat\":14.5002,\"lng\":75.5002,\"speed_kmh\":30.0}", null);

        // Create order with dropoff ~2.5 km north
        double dropLat = 14.5220;
        double dropLng = 75.5002;
        HttpResponse<String> orderRes = sendJson("POST", "/api/orders", customerToken,
                """
                {"restaurant_id":"%s","items":[{"name":"Paneer Tikka","quantity":1,"price":320.00}],"dropoff":{"lat":%s,"lng":%s}}
                """.formatted(restaurantId, dropLat, dropLng),
                Map.of("Idempotency-Key", "sse-" + UUID.randomUUID()));
        assertEquals(201, orderRes.statusCode());
        String orderId = objectMapper.readTree(orderRes.body()).path("id").asText();

        // Open REAL HTTP SSE connection using ?token= query param
        List<JsonNode> receivedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch snapshotLatch = new CountDownLatch(1);
        CountDownLatch assignedLatch = new CountDownLatch(1);
        CountDownLatch locationLatch = new CountDownLatch(2);
        CountDownLatch streamClosedLatch = new CountDownLatch(1);

        HttpRequest sseReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/api/orders/" + orderId + "/track?token=" + customerToken))
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        CompletableFuture<Integer> sseFuture = CompletableFuture.supplyAsync(() -> {
            try {
                HttpResponse<java.io.InputStream> resp = httpClient.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() != 200) return resp.statusCode();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("data:")) {
                            String jsonStr = line.substring(5).trim();
                            JsonNode ev = objectMapper.readTree(jsonStr);
                            receivedEvents.add(ev);
                            String evType = ev.path("event").asText();
                            if ("snapshot".equals(evType)) snapshotLatch.countDown();
                            if ("rider_assigned".equals(evType)) assignedLatch.countDown();
                            if ("location_update".equals(evType)) locationLatch.countDown();
                        }
                    }
                }
                streamClosedLatch.countDown();
                return 200;
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        assertTrue(snapshotLatch.await(5, TimeUnit.SECONDS), "Initial SSE snapshot must arrive immediately");

        // Pay via signed webhook -> explicitly verify explicit restaurant ACCEPTED also works -> mark READY
        sendValidWebhook(orderId, 320.00);
        HttpResponse<String> explicitAccept = sendJson("POST", "/api/orders/" + orderId + "/status",
                restaurantToken, "{\"status\":\"ACCEPTED\"}", null);
        assertEquals(200, explicitAccept.statusCode());

        HttpResponse<String> readyRes = sendJson("POST", "/api/orders/" + orderId + "/status",
                restaurantToken, "{\"status\":\"READY\"}", null);
        assertEquals(200, readyRes.statusCode());

        // Wait for offer & accept
        String offerId = awaitOfferForRider(riderId, riderToken, orderId, 5000);
        assertNotNull(offerId, "Rider should receive async dispatch offer");
        HttpResponse<String> acceptRes = sendJson("POST", "/api/riders/" + riderId + "/offers/" + offerId + "/accept",
                riderToken, null, null);
        assertEquals(200, acceptRes.statusCode());
        assertTrue(assignedLatch.await(5, TimeUnit.SECONDS), "SSE stream must receive rider_assigned event");

        // Transition to PICKED_UP, then send 2 progressive GPS pings moving closer to dropoff
        assertEquals(200, sendJson("POST", "/api/orders/" + orderId + "/status",
                riderToken, "{\"status\":\"PICKED_UP\"}", null).statusCode());

        assertEquals(200, sendJson("POST", "/api/riders/" + riderId + "/location",
                riderToken, "{\"lat\":14.5050,\"lng\":75.5002,\"speed_kmh\":30.0}", null).statusCode());
        assertEquals(200, sendJson("POST", "/api/riders/" + riderId + "/location",
                riderToken, "{\"lat\":14.5190,\"lng\":75.5002,\"speed_kmh\":30.0}", null).statusCode());

        assertTrue(locationLatch.await(5, TimeUnit.SECONDS), "SSE stream must receive live location_update events");

        // Transition to DELIVERED -> stream must close cleanly without 401/403 async error
        assertEquals(200, sendJson("POST", "/api/orders/" + orderId + "/status",
                riderToken, "{\"status\":\"DELIVERED\"}", null).statusCode());

        assertTrue(streamClosedLatch.await(5, TimeUnit.SECONDS), "SSE stream must close cleanly after DELIVERED");
        assertEquals(200, sseFuture.get(5, TimeUnit.SECONDS));

        // Verify decreasing ETA across the 2 location_update events and no unauthorized error JSON injected
        List<JsonNode> locUpdates = receivedEvents.stream()
                .filter(e -> "location_update".equals(e.path("event").asText()))
                .toList();
        assertTrue(locUpdates.size() >= 2);
        int eta1 = locUpdates.get(0).path("eta_seconds").asInt();
        int eta2 = locUpdates.get(locUpdates.size() - 1).path("eta_seconds").asInt();
        assertTrue(eta2 < eta1, "ETA must decrease as rider approaches dropoff (eta1=" + eta1 + ", eta2=" + eta2 + ")");
        assertTrue(receivedEvents.stream().noneMatch(e -> e.has("error")),
                "No spurious 401/403 error payload may appear on async SSE completion");
    }

    @Test
    void silentRiderOver60SecondsGoesOfflineAndIsSkippedByDispatch() throws Exception {
        double baseLat = 15.1000;
        double baseLng = 76.1000;
        JsonNode actors = createActors(2, 1, 1, baseLat, baseLng, 2);
        String rider1Id = actors.path("riders").get(0).path("id").asText();
        String rider1Token = actors.path("riders").get(0).path("token").asText();
        String rider2Id = actors.path("riders").get(1).path("id").asText();
        String rider2Token = actors.path("riders").get(1).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        // Position Rider 1 VERY close (20m) and Rider 2 farther (800m)
        OrderResponseCoords restCoords = getRestaurantCoords(restaurantId);
        sendJson("POST", "/api/riders/" + rider1Id + "/location", rider1Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(restCoords.lat + 0.0001, restCoords.lng), null);
        sendJson("POST", "/api/riders/" + rider2Id + "/location", rider2Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(restCoords.lat + 0.0070, restCoords.lng), null);

        // Simulate Rider 1 going silent for 65 seconds (TTL expired + stale heartbeat)
        redisTemplate.delete(LocationRedisKeys.riderOnline(rider1Id));
        redisTemplate.opsForZSet().add(LocationRedisKeys.RIDERS_HEARTBEAT, rider1Id,
                Instant.now().minusSeconds(65).toEpochMilli());

        // Even BEFORE sweeper runs, online check must report false
        assertFalse(riderLocationService.isRiderOnline(UUID.fromString(rider1Id)));
        // Run sweeper to verify GEO eviction + Postgres is_online=false update
        riderLocationService.evictOfflineRiders();
        assertFalse(riderRepository.findById(UUID.fromString(rider1Id)).orElseThrow().isOnline());

        // Create, pay, and mark order READY -> must skip silent Rider 1 and offer directly to online Rider 2
        String orderId = createPaidAndReadyOrder(customerToken, restaurantId, restaurantToken, 199.0);
        String rider2Offer = awaitOfferForRider(rider2Id, rider2Token, orderId, 5000);
        assertNotNull(rider2Offer, "Dispatch must skip offline Rider 1 and offer to online Rider 2");

        HttpResponse<String> rider1Offers = sendJson("GET", "/api/riders/" + rider1Id + "/offers", rider1Token, null, null);
        assertEquals(0, objectMapper.readTree(rider1Offers.body()).path("offers").size(),
                "Silent offline Rider 1 must receive zero offers");
    }

    @Test
    void offerTimeoutAutomaticallyReoffersToSecondNearestRiderAndRejectsLateAccept() throws Exception {
        // Note: app.dispatch.offer-timeout-seconds=2 in this test profile
        double baseLat = 15.6000;
        double baseLng = 76.6000;
        JsonNode actors = createActors(2, 1, 1, baseLat, baseLng, 2);
        String rider1Id = actors.path("riders").get(0).path("id").asText();
        String rider1Token = actors.path("riders").get(0).path("token").asText();
        String rider2Id = actors.path("riders").get(1).path("id").asText();
        String rider2Token = actors.path("riders").get(1).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        OrderResponseCoords restCoords = getRestaurantCoords(restaurantId);
        // Rider 1 is nearest (~30m), Rider 2 is 2nd nearest (~700m)
        sendJson("POST", "/api/riders/" + rider1Id + "/location", rider1Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(restCoords.lat + 0.0002, restCoords.lng), null);
        sendJson("POST", "/api/riders/" + rider2Id + "/location", rider2Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(restCoords.lat + 0.0065, restCoords.lng), null);

        String orderId = createPaidAndReadyOrder(customerToken, restaurantId, restaurantToken, 280.0);

        // 1. Nearest Rider 1 gets the initial offer
        String offer1Id = awaitOfferForRider(rider1Id, rider1Token, orderId, 4000);
        assertNotNull(offer1Id, "Nearest Rider 1 must receive attempt #1");

        // 2. Rider 1 ignores the offer past the 2s timeout -> worker expires offer1 and re-offers to Rider 2!
        String offer2Id = awaitOfferForRider(rider2Id, rider2Token, orderId, 6000);
        assertNotNull(offer2Id, "After timeout, order must automatically re-offer to 2nd nearest Rider 2");

        // 3. Rider 1 tries to accept the timed-out offer1 -> rejected with 409 OFFER_EXPIRED
        HttpResponse<String> lateAccept = sendJson("POST", "/api/riders/" + rider1Id + "/offers/" + offer1Id + "/accept",
                rider1Token, null, null);
        assertEquals(409, lateAccept.statusCode());
        assertEquals("OFFER_EXPIRED", objectMapper.readTree(lateAccept.body()).path("error").path("code").asText());

        // 4. Rider 2 accepts offer2 cleanly
        HttpResponse<String> rider2Accept = sendJson("POST", "/api/riders/" + rider2Id + "/offers/" + offer2Id + "/accept",
                rider2Token, null, null);
        assertEquals(200, rider2Accept.statusCode());
        assertEquals(rider2Id, objectMapper.readTree(rider2Accept.body()).path("rider_id").asText());
    }

    @Test
    void concurrentDoubleAcceptRaceOnSameOrderAllowsStrictlyOneWinner() throws Exception {
        double baseLat = 16.1000;
        double baseLng = 77.1000;
        JsonNode actors = createActors(2, 1, 1, baseLat, baseLng, 2);
        UUID rider1Id = UUID.fromString(actors.path("riders").get(0).path("id").asText());
        String rider1Token = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        OrderResponseCoords restCoords = getRestaurantCoords(restaurantId);
        sendJson("POST", "/api/riders/" + rider1Id + "/location", rider1Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(restCoords.lat + 0.0002, restCoords.lng), null);

        String orderId = createPaidAndReadyOrder(customerToken, restaurantId, restaurantToken, 210.0);
        String offerId = awaitOfferForRider(rider1Id.toString(), rider1Token, orderId, 4000);
        assertNotNull(offerId);

        // Race 8 concurrent HTTP accept threads against the exact same order/offer
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit(() -> {
                startGate.await();
                HttpResponse<String> res = sendJson("POST",
                        "/api/riders/" + rider1Id + "/offers/" + offerId + "/accept",
                        rider1Token, null, null);
                if (res.statusCode() == 200) wins.incrementAndGet();
                else if (res.statusCode() == 409) conflicts.incrementAndGet();
                else fail("Unexpected status code in accept race: " + res.statusCode() + " " + res.body());
                return null;
            }));
        }
        startGate.countDown();
        for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(1, wins.get(), "Exactly 1 concurrent accept may win");
        assertEquals(7, conflicts.get(), "All other 7 concurrent accepts must receive 409");
        assertEquals(1, riderRepository.findById(rider1Id).orElseThrow().getActiveOrdersCount());

        // Also race 2 DIFFERENT riders concurrently on a second order across timeout/handover boundary
        UUID rider2Id = UUID.fromString(actors.path("riders").get(1).path("id").asText());
        String rider2Token = actors.path("riders").get(1).path("token").asText();
        sendJson("POST", "/api/riders/" + rider2Id + "/location", rider2Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(restCoords.lat + 0.0050, restCoords.lng), null);

        String order2Id = createPaidAndReadyOrder(customerToken, restaurantId, restaurantToken, 230.0);
        String r1Offer = awaitOfferForRider(rider1Id.toString(), rider1Token, order2Id, 4000);
        assertNotNull(r1Offer);
        // Wait for r1Offer to time out (2s) so r2Offer is issued to Rider 2
        String r2Offer = awaitOfferForRider(rider2Id.toString(), rider2Token, order2Id, 6000);
        assertNotNull(r2Offer);

        // Now Rider 1 (on r1Offer) and Rider 2 (on r2Offer) click accept AT THE EXACT SAME INSTANT!
        ExecutorService twoRiderPool = Executors.newFixedThreadPool(2);
        CountDownLatch twoRiderGate = new CountDownLatch(1);
        Future<HttpResponse<String>> r1Res = twoRiderPool.submit(() -> {
            twoRiderGate.await();
            return sendJson("POST", "/api/riders/" + rider1Id + "/offers/" + r1Offer + "/accept", rider1Token, null, null);
        });
        Future<HttpResponse<String>> r2Res = twoRiderPool.submit(() -> {
            twoRiderGate.await();
            return sendJson("POST", "/api/riders/" + rider2Id + "/offers/" + r2Offer + "/accept", rider2Token, null, null);
        });
        twoRiderGate.countDown();
        int code1 = r1Res.get(10, TimeUnit.SECONDS).statusCode();
        int code2 = r2Res.get(10, TimeUnit.SECONDS).statusCode();
        twoRiderPool.shutdownNow();

        assertEquals(409, code1, "Rider 1 on timed-out offer must get 409");
        assertEquals(200, code2, "Rider 2 on active offer must win cleanly with 200");
        assertEquals(rider2Id, orderRepository.findById(UUID.fromString(order2Id)).orElseThrow().getRiderId());
    }

    @Test
    void bonusFeaturesRouteBatchingSurgeAndRateLimitingAllWorkEndToEnd() throws Exception {
        // --- BONUS 1: Route Batching (2 collinear orders linked via batch_group_id) ---
        double baseLat = 16.7000;
        double baseLng = 77.7000;
        JsonNode actors = createActors(2, 1, 1, baseLat, baseLng, 2);
        String rider1Id = actors.path("riders").get(0).path("id").asText();
        String rider1Token = actors.path("riders").get(0).path("token").asText();
        String rider2Id = actors.path("riders").get(1).path("id").asText();
        String rider2Token = actors.path("riders").get(1).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        OrderResponseCoords rest = getRestaurantCoords(restaurantId);
        // Both Rider 1 and Rider 2 are ~200m from the restaurant
        sendJson("POST", "/api/riders/" + rider1Id + "/location", rider1Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(rest.lat + 0.0010, rest.lng), null);
        sendJson("POST", "/api/riders/" + rider2Id + "/location", rider2Token,
                "{\"lat\":%s,\"lng\":%s,\"speed_kmh\":25.0}".formatted(rest.lat + 0.0012, rest.lng), null);

        // Order A heads North (~1.5 km) -> Rider 1 accepts Order A
        String orderA = createCustomDropoffReadyOrder(customerToken, restaurantId, restaurantToken,
                rest.lat + 0.014, rest.lng + 0.001);
        String offerA = awaitOfferForRider(rider1Id, rider1Token, orderA, 5000);
        assertNotNull(offerA);
        assertEquals(200, sendJson("POST", "/api/riders/" + rider1Id + "/offers/" + offerA + "/accept",
                rider1Token, null, null).statusCode());

        // Order B at same restaurant ALSO heads North (~1.7 km, cosine similarity ~1.0)
        // BatchingScorer gives Rider 1 a -0.8 km batch bonus so Rider 1 wins Order B as a batched offer!
        String orderB = createCustomDropoffReadyOrder(customerToken, restaurantId, restaurantToken,
                rest.lat + 0.016, rest.lng + 0.0012);
        String offerB = awaitOfferForRider(rider1Id, rider1Token, orderB, 5000);
        assertNotNull(offerB, "Rider 1 with collinear READY order should receive batched second offer");

        HttpResponse<String> acceptB = sendJson("POST", "/api/riders/" + rider1Id + "/offers/" + offerB + "/accept",
                rider1Token, null, null);
        assertEquals(200, acceptB.statusCode());
        JsonNode acceptBJson = objectMapper.readTree(acceptB.body());
        assertTrue(acceptBJson.path("is_batched").asBoolean(), "Second collinear offer must be marked is_batched=true");
        String batchGroupId = acceptBJson.path("batch_group_id").asText(null);
        assertNotNull(batchGroupId);

        OrderEntity dbOrderA = orderRepository.findById(UUID.fromString(orderA)).orElseThrow();
        OrderEntity dbOrderB = orderRepository.findById(UUID.fromString(orderB)).orElseThrow();
        assertEquals(dbOrderA.getBatchGroupId(), dbOrderB.getBatchGroupId(),
                "Both batched orders must share the exact same non-null batch_group_id");

        // --- BONUS 2: Surge-Aware Assignment & /api/ops/surge ---
        double surgeLat = 17.3000;
        double surgeLng = 78.3000;
        // 0 riders, 1 restaurant, 1 customer -> high demand/supply ratio (> 1.5) triggers surge > 1.00x!
        JsonNode surgeActors = createActors(0, 1, 1, surgeLat, surgeLng, 2);
        String surgeRestId = surgeActors.path("restaurants").get(0).path("id").asText();
        String surgeRestToken = surgeActors.path("restaurants").get(0).path("token").asText();
        String surgeCustToken = surgeActors.path("customers").get(0).path("token").asText();

        String surgeOrder1 = createPaidAndReadyOrder(surgeCustToken, surgeRestId, surgeRestToken, 200.0);
        assertNotNull(surgeOrder1);
        // Give async worker 500ms to evaluate surge zone on surgeOrder1
        Thread.sleep(600);

        // Next item-priced order in that surging zone automatically picks up surge_multiplier > 1.00!
        HttpResponse<String> surgedOrderRes = sendJson("POST", "/api/orders", surgeCustToken,
                """
                {"restaurant_id":"%s","items":[{"name":"Biryani","quantity":1,"price":200.00}]}
                """.formatted(surgeRestId), null);
        assertEquals(201, surgedOrderRes.statusCode());
        JsonNode surgedOrderJson = objectMapper.readTree(surgedOrderRes.body());
        assertTrue(surgedOrderJson.path("surge_multiplier").asDouble() > 1.0,
                "Order in surging zone must reflect surge_multiplier > 1.0");
        assertTrue(surgedOrderJson.path("total").asDouble() > 200.0,
                "Item-computed total in surging zone must apply surge multiplier");

        // Register an admin and verify GET /api/ops/surge exposes active surge zones
        String adminToken = registerAdmin();
        HttpResponse<String> opsSurge = sendJson("GET", "/api/ops/surge", adminToken, null, null);
        assertEquals(200, opsSurge.statusCode());
        assertTrue(objectMapper.readTree(opsSurge.body()).path("zones").size() >= 1);

        // --- BONUS 3: Distributed Rate Limiting (X-RateLimit-* headers + 429 enforcement) ---
        appProperties.getRateLimit().setSupportRequestsPerMinute(2);
        HttpResponse<String> rl1 = sendJson("POST", "/api/support/ask", surgeCustToken,
                "{\"question\":\"Where is my order?\"}", null);
        assertEquals(200, rl1.statusCode());
        assertTrue(rl1.headers().firstValue("X-RateLimit-Limit").isPresent());
        assertTrue(rl1.headers().firstValue("X-RateLimit-Remaining").isPresent());

        HttpResponse<String> rl2 = sendJson("POST", "/api/support/ask", surgeCustToken,
                "{\"question\":\"Why is it late?\"}", null);
        assertEquals(200, rl2.statusCode());

        HttpResponse<String> rl3 = sendJson("POST", "/api/support/ask", surgeCustToken,
                "{\"question\":\"Status update please\"}", null);
        assertEquals(429, rl3.statusCode(), "3rd request above limit=2 must return 429");
        assertTrue(rl3.headers().firstValue("Retry-After").isPresent());
        JsonNode rl3Err = objectMapper.readTree(rl3.body());
        assertEquals("RATE_LIMIT_EXCEEDED", rl3Err.path("error").path("code").asText());
    }

    @Test
    void contractsEvalFlagIdempotencyConflictSupportAuthAndConsistentErrors() throws Exception {
        // 1. ENABLE_EVAL_HOOKS=false must return 404 in consistent error envelope
        appProperties.getEval().setEnabled(false);
        HttpResponse<String> disabledEval = sendJson("POST", "/api/eval/actors", null, "{}", null);
        assertEquals(404, disabledEval.statusCode());
        assertConsistentError(disabledEval.body(), "EVAL_HOOKS_DISABLED");
        appProperties.getEval().setEnabled(true);

        // 2. Empty {} to /api/eval/actors succeeds gracefully when enabled
        HttpResponse<String> emptyActors = sendJson("POST", "/api/eval/actors", null, "{}", null);
        assertEquals(201, emptyActors.statusCode());

        JsonNode actors = createActors(1, 1, 2, 18.1000, 79.1000, 2);
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String cust1Token = actors.path("customers").get(0).path("token").asText();
        String cust2Token = actors.path("customers").get(1).path("token").asText();

        // 3. Minimal payload order creation (restaurant_id + total only, no dropoff) + Idempotency conflict 409
        String idemKey = "conflict-" + UUID.randomUUID();
        HttpResponse<String> o1 = sendJson("POST", "/api/orders", cust1Token,
                "{\"restaurant_id\":\"" + restId + "\",\"total\":150.00}",
                Map.of("Idempotency-Key", idemKey));
        assertEquals(201, o1.statusCode());
        JsonNode o1Json = objectMapper.readTree(o1.body());
        assertTrue(o1Json.hasNonNull("id"));
        assertEquals("PLACED", o1Json.path("status").asText());
        assertEquals(150.00, o1Json.path("total").asDouble(), 0.01);
        String orderId = o1Json.path("id").asText();

        // Same Idempotency-Key with different total -> 409 IDEMPOTENCY_KEY_CONFLICT
        HttpResponse<String> oConflict = sendJson("POST", "/api/orders", cust1Token,
                "{\"restaurant_id\":\"" + restId + "\",\"total\":999.00}",
                Map.of("Idempotency-Key", idemKey));
        assertEquals(409, oConflict.statusCode());
        assertConsistentError(oConflict.body(), "IDEMPOTENCY_KEY_CONFLICT");

        // 4. Support: Customer 2 asking about Customer 1's order -> 403 FORBIDDEN
        HttpResponse<String> forbiddenSupport = sendJson("POST", "/api/support/ask", cust2Token,
                "{\"question\":\"Where is order " + orderId + "?\"}", null);
        assertEquals(403, forbiddenSupport.statusCode());
        assertConsistentError(forbiddenSupport.body(), "FORBIDDEN");

        // Customer 1 asking with order UUID embedded in question text (no order_id field) -> 200 OK
        HttpResponse<String> embeddedUuidSupport = sendJson("POST", "/api/support/ask", cust1Token,
                "{\"question\":\"Where is order " + orderId + "?\"}", null);
        assertEquals(200, embeddedUuidSupport.statusCode());
        assertEquals(orderId, objectMapper.readTree(embeddedUuidSupport.body()).path("order_id").asText());

        // 5. Consistent error envelope checks across 400, 401, 404, 405, 415
        HttpResponse<String> err400 = sendJson("POST", "/api/orders", cust1Token,
                "{\"restaurant_id\":\"" + restId + "\"}", null);
        assertEquals(400, err400.statusCode());
        assertConsistentError(err400.body(), "VALIDATION_ERROR");

        HttpResponse<String> err401 = sendJson("GET", "/api/orders/" + orderId, null, null, null);
        assertEquals(401, err401.statusCode());
        assertConsistentError(err401.body(), "UNAUTHORIZED");

        HttpResponse<String> err404 = sendJson("GET", "/api/orders/" + UUID.randomUUID(), cust1Token, null, null);
        assertEquals(404, err404.statusCode());
        assertConsistentError(err404.body(), "ORDER_NOT_FOUND");

        HttpResponse<String> err405 = sendJson("DELETE", "/api/orders", cust1Token, null, null);
        assertEquals(405, err405.statusCode());
        assertConsistentError(err405.body(), "METHOD_NOT_ALLOWED");

        HttpRequest plainTextPost = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/api/orders"))
                .header("Authorization", "Bearer " + cust1Token)
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("hello"))
                .build();
        HttpResponse<String> err415 = httpClient.send(plainTextPost, HttpResponse.BodyHandlers.ofString());
        assertEquals(415, err415.statusCode());
        assertConsistentError(err415.body(), "UNSUPPORTED_MEDIA_TYPE");
    }

    // ---- Helpers ----

    private void assertConsistentError(String body, String expectedCode) throws Exception {
        JsonNode root = objectMapper.readTree(body);
        JsonNode err = root.path("error");
        assertFalse(err.isMissingNode(), "Error envelope must contain top-level 'error' object: " + body);
        assertEquals(expectedCode, err.path("code").asText());
        assertFalse(err.path("message").asText().isBlank());
        assertFalse(err.path("request_id").asText().isBlank());
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }

    private JsonNode createActors(int riders, int restaurants, int customers,
                                  double lat, double lng, int capacity) throws Exception {
        String body = """
                {"riders":%d,"restaurants":%d,"customers":%d,"near":{"lat":%s,"lng":%s},"rider_capacity":%d}
                """.formatted(riders, restaurants, customers, lat, lng, capacity);
        HttpResponse<String> res = sendJson("POST", "/api/eval/actors", null, body, null);
        assertEquals(201, res.statusCode(), "Failed creating eval actors: " + res.body());
        return objectMapper.readTree(res.body());
    }

    private record OrderResponseCoords(double lat, double lng) {}

    private OrderResponseCoords getRestaurantCoords(String restaurantId) {
        return jdbcTemplate.queryForObject(
                "SELECT lat, lng FROM restaurants WHERE id = ?",
                (rs, rowNum) -> new OrderResponseCoords(rs.getDouble("lat"), rs.getDouble("lng")),
                UUID.fromString(restaurantId)
        );
    }

    private String createPaidAndReadyOrder(String customerToken, String restaurantId,
                                           String restaurantToken, double total) throws Exception {
        HttpResponse<String> created = sendJson("POST", "/api/orders", customerToken,
                "{\"restaurant_id\":\"" + restaurantId + "\",\"total\":" + total + "}",
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(201, created.statusCode());
        String orderId = objectMapper.readTree(created.body()).path("id").asText();
        sendValidWebhook(orderId, total);
        HttpResponse<String> ready = sendJson("POST", "/api/orders/" + orderId + "/status",
                restaurantToken, "{\"status\":\"READY\"}", null);
        assertEquals(200, ready.statusCode());
        return orderId;
    }

    private String createCustomDropoffReadyOrder(String customerToken, String restaurantId,
                                                 String restaurantToken, double dropLat, double dropLng) throws Exception {
        String body = """
                {"restaurant_id":"%s","total":220.00,"dropoff":{"lat":%s,"lng":%s}}
                """.formatted(restaurantId, dropLat, dropLng);
        HttpResponse<String> created = sendJson("POST", "/api/orders", customerToken, body, null);
        assertEquals(201, created.statusCode());
        String orderId = objectMapper.readTree(created.body()).path("id").asText();
        sendValidWebhook(orderId, 220.00);
        assertEquals(200, sendJson("POST", "/api/orders/" + orderId + "/status",
                restaurantToken, "{\"status\":\"READY\"}", null).statusCode());
        return orderId;
    }

    private void sendValidWebhook(String orderId, double amount) throws Exception {
        String wh = "{\"id\":\"evt_" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":" + amount + "}}";
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(
                WEBHOOK_SECRET, ts, wh.getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> res = sendJson("POST", "/api/payments/webhook", null, wh, Map.of("X-Signature", sig));
        assertEquals(200, res.statusCode(), "Webhook failed: " + res.body());
    }

    private String awaitOfferForRider(String riderId, String riderToken, String orderId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> res = sendJson("GET", "/api/riders/" + riderId + "/offers", riderToken, null, null);
            if (res.statusCode() == 200) {
                for (JsonNode o : objectMapper.readTree(res.body()).path("offers")) {
                    if (orderId.equals(o.path("order_id").asText())) {
                        return o.path("offer_id").asText();
                    }
                }
            }
            Thread.sleep(150);
        }
        return null;
    }

    private String registerAdmin() throws Exception {
        String body = """
                {"email":"admin-%s@tomato.live","password":"adminpassword","name":"Ops Admin","role":"ADMIN"}
                """.formatted(UUID.randomUUID());
        HttpResponse<String> res = sendJson("POST", "/api/auth/register", null, body, null);
        assertEquals(201, res.statusCode());
        return objectMapper.readTree(res.body()).path("token").asText();
    }

    private HttpResponse<String> sendJson(String method, String path, String token,
                                          String jsonBody, Map<String, String> extraHeaders) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + path))
                .timeout(Duration.ofSeconds(10));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (extraHeaders != null) extraHeaders.forEach(b::header);
        if (jsonBody != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else if ("POST".equals(method) || "PUT".equals(method)) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
