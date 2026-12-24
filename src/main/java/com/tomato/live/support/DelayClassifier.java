package com.tomato.live.support;

import com.tomato.live.orders.OrderStatus;
import com.tomato.live.orders.PaymentStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Classifies delay root causes strictly from grounded tool outputs for Ops triage (M7).
 */
@Component
public class DelayClassifier {

    public record DelayClassification(
            DelayReasonCode reasonCode,
            double confidence,
            List<String> evidence,
            String opsAction
    ) {}

    public DelayClassification classify(Map<String, Object> details,
                                        Map<String, Object> timeline,
                                        Map<String, Object> tracking,
                                        Map<String, Object> dispatch) {
        OrderStatus status = OrderStatus.valueOf(String.valueOf(details.get("status")));
        PaymentStatus payment = PaymentStatus.valueOf(String.valueOf(details.get("payment_status")));
        int avgPrepMin = ((Number) details.getOrDefault("avg_prep_minutes", 15)).intValue();
        boolean riderAssigned = Boolean.TRUE.equals(details.get("rider_assigned"));

        long placedToAccepted = ((Number) timeline.getOrDefault("placed_to_accepted_seconds", 0L)).longValue();
        long prepSec = ((Number) timeline.getOrDefault("prep_seconds", 0L)).longValue();
        long dispatchWaitSec = ((Number) timeline.getOrDefault("dispatch_wait_seconds", 0L)).longValue();
        long pickupWaitSec = ((Number) timeline.getOrDefault("pickup_wait_seconds", 0L)).longValue();
        long transitSec = ((Number) timeline.getOrDefault("transit_seconds", 0L)).longValue();

        boolean riderOnline = Boolean.TRUE.equals(tracking.get("rider_online"));
        long expiredOffers = ((Number) dispatch.getOrDefault("expired_offers", 0L)).longValue();
        long declinedOffers = ((Number) dispatch.getOrDefault("declined_offers", 0L)).longValue();
        int nearbyRiders = ((Number) dispatch.getOrDefault("nearby_online_riders", 0)).intValue();
        boolean surging = Boolean.TRUE.equals(dispatch.get("zone_surging"));

        List<String> evidence = new ArrayList<>();

        if (status == OrderStatus.DELIVERED) {
            evidence.add("Order has already been delivered.");
            return new DelayClassification(DelayReasonCode.ORDER_DELIVERED, 1.0, evidence, "No ops action needed");
        }
        if (status == OrderStatus.CANCELLED) {
            evidence.add("Order is cancelled.");
            return new DelayClassification(DelayReasonCode.ORDER_CANCELLED, 1.0, evidence, "Verify refund if paid");
        }

        // 1. Unpaid order stuck in PLACED
        if (status == OrderStatus.PLACED && payment != PaymentStatus.PAID) {
            evidence.add("Order is in PLACED with payment_status=" + payment + " for " + (placedToAccepted / 60) + "m.");
            return new DelayClassification(DelayReasonCode.PAYMENT_PENDING, 0.98, evidence,
                    "Prompt customer to complete payment or check payment webhook delivery");
        }

        // 2. Paid order waiting for restaurant acceptance
        if (status == OrderStatus.PLACED && placedToAccepted > 300) {
            evidence.add("Paid order has waited " + (placedToAccepted / 60) + "m for restaurant acceptance.");
            return new DelayClassification(DelayReasonCode.RESTAURANT_ACCEPTANCE_DELAY, 0.92, evidence,
                    "Contact restaurant tablet/merchant support");
        }

        // 3. Kitchen preparation overrun
        if (status == OrderStatus.ACCEPTED && prepSec > (avgPrepMin * 60L + 300)) {
            evidence.add("Order has been in ACCEPTED (kitchen prep) for " + (prepSec / 60) + "m (expected ~" + avgPrepMin + "m).");
            return new DelayClassification(DelayReasonCode.RESTAURANT_PREP_DELAY, 0.93, evidence,
                    "Flag kitchen delay and notify customer of revised prep ETA");
        }

        // 4. READY without rider assigned
        if (status == OrderStatus.READY && !riderAssigned) {
            if (expiredOffers + declinedOffers >= 1) {
                evidence.add("Order is READY with " + expiredOffers + " expired and " + declinedOffers + " declined rider offers.");
                if (surging) evidence.add("Pickup zone is currently experiencing surge demand.");
                return new DelayClassification(DelayReasonCode.DISPATCH_OFFER_TIMEOUTS, 0.94, evidence,
                        "Escalate dispatch priority and expand search radius");
            }
            if (nearbyRiders == 0 || dispatchWaitSec > 180 || surging) {
                evidence.add("Order has been READY unassigned for " + dispatchWaitSec + "s with " + nearbyRiders + " nearby online riders.");
                if (surging) evidence.add("Zone demand exceeds local rider supply (surge active).");
                return new DelayClassification(DelayReasonCode.NO_RIDERS_AVAILABLE, 0.91, evidence,
                        "Incentivize riders into surging zone / widen dispatch radius");
            }
        }

        // 5. Assigned rider went offline (>60s silence)
        if (riderAssigned && !riderOnline && (status == OrderStatus.READY || status == OrderStatus.PICKED_UP)) {
            evidence.add("Assigned rider has no GPS heartbeat in the last 60s (offline).");
            return new DelayClassification(DelayReasonCode.RIDER_OFFLINE_SIGNAL_LOST, 0.95, evidence,
                    "Contact assigned rider immediately; consider manual reassignment if not picked up");
        }

        // 6. Rider assigned but taking long to pick up
        if (status == OrderStatus.READY && riderAssigned && pickupWaitSec > 600) {
            evidence.add("Rider has been assigned for " + (pickupWaitSec / 60) + "m without marking PICKED_UP.");
            return new DelayClassification(DelayReasonCode.RIDER_PICKUP_DELAY, 0.89, evidence,
                    "Check rider arrival at restaurant / handoff bottleneck");
        }

        // 7. Long transit after pickup
        if (status == OrderStatus.PICKED_UP && transitSec > 1500) {
            evidence.add("Order has been in PICKED_UP transit for " + (transitSec / 60) + "m.");
            return new DelayClassification(DelayReasonCode.TRANSIT_DELAY, 0.88, evidence,
                    "Monitor rider route for traffic or address issue");
        }

        // Check if an earlier stage already caused noticeable cumulative delay
        if (prepSec > (avgPrepMin * 60L + 300)) {
            evidence.add("Kitchen preparation took " + (prepSec / 60) + "m (exceeding expected " + avgPrepMin + "m).");
            return new DelayClassification(DelayReasonCode.RESTAURANT_PREP_DELAY, 0.85, evidence,
                    "Log restaurant prep SLA breach");
        }

        evidence.add("Order is progressing normally in status " + status + ".");
        return new DelayClassification(DelayReasonCode.ON_TIME, 0.95, evidence, "No ops escalation needed");
    }
}
