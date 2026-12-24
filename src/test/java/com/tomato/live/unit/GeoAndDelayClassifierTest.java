package com.tomato.live.unit;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.support.DelayClassifier;
import com.tomato.live.support.DelayReasonCode;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GeoAndDelayClassifierTest {

    private final DelayClassifier classifier = new DelayClassifier();

    @Test
    void computesSensibleDistanceEtaAndBatchDirection() {
        double km = GeoUtils.haversineKm(12.9716, 77.5946, 12.9816, 77.5946);
        assertTrue(km > 1.0 && km < 1.2, "Expected ~1.11km, got " + km);

        int etaSec = GeoUtils.travelTimeSeconds(GeoUtils.roadDistanceKm(12.9716, 77.5946, 12.9816, 77.5946), 25.0);
        assertTrue(etaSec > 150 && etaSec < 300, "Expected ~208s, got " + etaSec);

        // Two north-bound routes should have high cosine similarity (~1.0)
        double sameDir = GeoUtils.directionCosineSimilarity(
                12.97, 77.59, 12.99, 77.59,
                12.971, 77.591, 12.995, 77.592);
        assertTrue(sameDir > 0.95);

        // Opposite routes (North vs South) should be ~-1.0
        double oppDir = GeoUtils.directionCosineSimilarity(
                12.97, 77.59, 12.99, 77.59,
                12.97, 77.59, 12.95, 77.59);
        assertTrue(oppDir < -0.95);
    }

    @Test
    void classifiesDelayReasonsAccurately() {
        var unpaid = classifier.classify(
                Map.of("status", "PLACED", "payment_status", "PENDING", "avg_prep_minutes", 15, "rider_assigned", false),
                Map.of("placed_to_accepted_seconds", 120L),
                Map.of("rider_online", false),
                Map.of("expired_offers", 0L, "declined_offers", 0L, "nearby_online_riders", 5, "zone_surging", false)
        );
        assertEquals(DelayReasonCode.PAYMENT_PENDING, unpaid.reasonCode());

        var timeouts = classifier.classify(
                Map.of("status", "READY", "payment_status", "PAID", "avg_prep_minutes", 15, "rider_assigned", false),
                Map.of("dispatch_wait_seconds", 95L),
                Map.of("rider_online", false),
                Map.of("expired_offers", 2L, "declined_offers", 1L, "nearby_online_riders", 4, "zone_surging", false)
        );
        assertEquals(DelayReasonCode.DISPATCH_OFFER_TIMEOUTS, timeouts.reasonCode());

        var offlineRider = classifier.classify(
                Map.of("status", "PICKED_UP", "payment_status", "PAID", "avg_prep_minutes", 15, "rider_assigned", true),
                Map.of("transit_seconds", 300L),
                Map.of("rider_online", false),
                Map.of("expired_offers", 0L, "declined_offers", 0L, "nearby_online_riders", 4, "zone_surging", false)
        );
        assertEquals(DelayReasonCode.RIDER_OFFLINE_SIGNAL_LOST, offlineRider.reasonCode());
    }
}
