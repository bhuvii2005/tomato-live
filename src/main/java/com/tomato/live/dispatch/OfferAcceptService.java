package com.tomato.live.dispatch;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.RiderEntity;
import com.tomato.live.auth.RiderRepository;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.locations.RiderLocationService;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.tracking.TrackingEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/**
 * Concurrency-critical offer lifecycle service.
 * Enforces strict global lock ordering everywhere:
 *   orders (UUID-sorted) -> dispatch_offers -> riders
 * Guarantees zero double assignment, zero capacity overflow, and zero deadlocks.
 */
@Service
public class OfferAcceptService {

    private static final Logger log = LoggerFactory.getLogger(OfferAcceptService.class);

    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchQueueService queueService;
    private final RiderLocationService locationService;
    private final TrackingEventPublisher trackingPublisher;
    private final TransactionTemplate transactionTemplate;
    private final JdbcTemplate jdbcTemplate;

    public OfferAcceptService(DispatchOfferRepository offerRepository,
                              OrderRepository orderRepository,
                              RiderRepository riderRepository,
                              DispatchQueueService queueService,
                              RiderLocationService locationService,
                              TrackingEventPublisher trackingPublisher,
                              TransactionTemplate transactionTemplate,
                              JdbcTemplate jdbcTemplate) {
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.queueService = queueService;
        this.locationService = locationService;
        this.trackingPublisher = trackingPublisher;
        this.transactionTemplate = transactionTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    public Map<String, Object> getOffersForRider(AuthenticatedUser actor, UUID riderId) {
        enforceRiderAccess(actor, riderId);
        List<DispatchOfferEntity> offers = offerRepository.findActivePendingOffersForRider(riderId, Instant.now());
        List<Map<String, Object>> items = new ArrayList<>(offers.size());
        for (DispatchOfferEntity o : offers) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("offer_id", o.getId());
            item.put("order_id", o.getOrderId());
            item.put("status", o.getStatus().name());
            item.put("attempt_number", o.getAttemptNumber());
            item.put("distance_km", o.getDistanceKm());
            item.put("is_batched", o.isBatched());
            item.put("expires_at", o.getExpiresAt());
            items.add(item);
        }
        return Map.of("offers", items);
    }

    private sealed interface AcceptOutcome {
        record Accepted(Map<String, Object> payload, OrderEntity order, UUID riderId, UUID offerId) implements AcceptOutcome {}
        record ExpiredLate(UUID orderId, UUID offerId) implements AcceptOutcome {}
        record Rejected(HttpStatus status, String code, String message, Map<String, Object> details) implements AcceptOutcome {}
    }

    /**
     * Atomically accepts a dispatch offer using pessimistic row locks in strict global order:
     *   1. Lock orders row(s) (FOR UPDATE, UUID-sorted when linking a batch partner)
     *   2. Lock dispatch_offers row (FOR UPDATE)
     *   3. Lock riders row (FOR UPDATE)
     * Uses TransactionTemplate so a late-expiry transition (PENDING -> EXPIRED) commits cleanly
     * BEFORE returning 409 OFFER_EXPIRED to the client.
     */
    public Map<String, Object> acceptOffer(AuthenticatedUser actor, UUID riderId, UUID offerId) {
        enforceRiderAccess(actor, riderId);

        DispatchOfferEntity preOffer = offerRepository.findById(offerId).orElse(null);
        if (preOffer == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND",
                    "Dispatch offer not found: " + offerId);
        }
        if (!preOffer.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Offer does not belong to rider " + riderId);
        }

        UUID targetOrderId = preOffer.getOrderId();
        UUID candidatePartnerId = null;
        if (preOffer.isBatched()) {
            List<OrderEntity> existingActive = orderRepository.findByRiderIdAndStatusIn(
                    riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
            for (OrderEntity existing : existingActive) {
                if (!existing.getId().equals(targetOrderId)) {
                    candidatePartnerId = existing.getId();
                    break;
                }
            }
        }
        final UUID partnerOrderId = candidatePartnerId;

        AcceptOutcome outcome;
        try {
            outcome = transactionTemplate.execute(tx -> {
                Instant now = Instant.now();

                // 1. Lock order row(s) in deterministic UUID ascending order
                OrderEntity order;
                OrderEntity partnerOrder = null;
                if (partnerOrderId != null) {
                    if (targetOrderId.toString().compareTo(partnerOrderId.toString()) <= 0) {
                        order = orderRepository.findByIdForUpdate(targetOrderId).orElse(null);
                        partnerOrder = orderRepository.findByIdForUpdate(partnerOrderId).orElse(null);
                    } else {
                        partnerOrder = orderRepository.findByIdForUpdate(partnerOrderId).orElse(null);
                        order = orderRepository.findByIdForUpdate(targetOrderId).orElse(null);
                    }
                } else {
                    order = orderRepository.findByIdForUpdate(targetOrderId).orElse(null);
                }

                // 2. Lock offer row
                DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId).orElse(null);
                if (offer == null) {
                    return new AcceptOutcome.Rejected(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND",
                            "Dispatch offer not found: " + offerId, null);
                }
                if (!offer.getRiderId().equals(riderId)) {
                    return new AcceptOutcome.Rejected(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Offer does not belong to rider " + riderId, null);
                }

                // Check current offer status
                if (offer.getStatus() != OfferStatus.PENDING) {
                    String code = switch (offer.getStatus()) {
                        case EXPIRED -> "OFFER_EXPIRED";
                        case ACCEPTED -> "OFFER_ALREADY_ACCEPTED";
                        case SUPERSEDED -> "ORDER_ALREADY_ASSIGNED";
                        case DECLINED -> "OFFER_DECLINED";
                        default -> "OFFER_NOT_PENDING";
                    };
                    return new AcceptOutcome.Rejected(HttpStatus.CONFLICT, code,
                            "Offer is no longer pending (status=" + offer.getStatus() + ")",
                            Map.of("offer_status", offer.getStatus().name()));
                }

                // Walkthrough Q2: Rider clicked accept AFTER 30s timeout (even if timeout worker hasn't run yet)
                if (!offer.getExpiresAt().isAfter(now)) {
                    offer.setStatus(OfferStatus.EXPIRED);
                    offer.setRespondedAt(now);
                    offerRepository.save(offer);
                    return new AcceptOutcome.ExpiredLate(offer.getOrderId(), offer.getId());
                }

                if (order == null) {
                    return new AcceptOutcome.Rejected(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                            "Order not found for offer", null);
                }
                if (order.getRiderId() != null) {
                    offer.setStatus(OfferStatus.SUPERSEDED);
                    offer.setRespondedAt(now);
                    offerRepository.save(offer);
                    return new AcceptOutcome.Rejected(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED",
                            "Order has already been assigned to another rider",
                            Map.of("order_id", order.getId().toString()));
                }
                if (order.getStatus() != OrderStatus.READY) {
                    offer.setStatus(OfferStatus.SUPERSEDED);
                    offer.setRespondedAt(now);
                    offerRepository.save(offer);
                    return new AcceptOutcome.Rejected(HttpStatus.CONFLICT, "ORDER_NOT_READY",
                            "Order is no longer in READY state (status=" + order.getStatus() + ")",
                            Map.of("order_status", order.getStatus().name()));
                }

                // 3. Lock rider row
                RiderEntity rider = riderRepository.findByIdForUpdate(riderId).orElse(null);
                if (rider == null) {
                    return new AcceptOutcome.Rejected(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND",
                            "Rider not found: " + riderId, null);
                }
                if (rider.getActiveOrdersCount() >= rider.getCapacity()) {
                    return new AcceptOutcome.Rejected(HttpStatus.CONFLICT, "RIDER_CAPACITY_EXCEEDED",
                            "Rider is already at maximum capacity (" + rider.getActiveOrdersCount() + "/" + rider.getCapacity() + ")",
                            Map.of("active_orders", rider.getActiveOrdersCount(), "capacity", rider.getCapacity()));
                }

                // Atomic state mutations (protected by DB partial unique index + CHECK constraint)
                offer.setStatus(OfferStatus.ACCEPTED);
                offer.setRespondedAt(now);
                offerRepository.save(offer);

                // Supersede any other stray pending offers for this order
                jdbcTemplate.update(
                        "UPDATE dispatch_offers SET status = 'SUPERSEDED', responded_at = NOW() " +
                                "WHERE order_id = ? AND id <> ? AND status = 'PENDING'",
                        order.getId(), offer.getId()
                );

                // Link batch group on already-locked partner order if this was a batched route offer
                if (offer.isBatched() && partnerOrder != null
                        && riderId.equals(partnerOrder.getRiderId())
                        && (partnerOrder.getStatus() == OrderStatus.READY || partnerOrder.getStatus() == OrderStatus.PICKED_UP)) {
                    UUID groupId = partnerOrder.getBatchGroupId() != null ? partnerOrder.getBatchGroupId() : UUID.randomUUID();
                    if (partnerOrder.getBatchGroupId() == null) {
                        partnerOrder.setBatchGroupId(groupId);
                        orderRepository.save(partnerOrder);
                    }
                    order.setBatchGroupId(groupId);
                }

                order.setRiderId(riderId);
                order.setAssignedAt(now);
                order.setUpdatedAt(now);
                orderRepository.save(order);

                rider.setActiveOrdersCount(rider.getActiveOrdersCount() + 1);
                rider.setUpdatedAt(now);
                riderRepository.saveAndFlush(rider);

                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("offer_id", offer.getId());
                payload.put("order_id", order.getId());
                payload.put("rider_id", riderId);
                payload.put("status", OfferStatus.ACCEPTED.name());
                payload.put("is_batched", offer.isBatched());
                payload.put("batch_group_id", order.getBatchGroupId());
                payload.put("rider_active_orders", rider.getActiveOrdersCount());
                payload.put("rider_capacity", rider.getCapacity());
                payload.put("assigned_at", now);

                return new AcceptOutcome.Accepted(payload, order, riderId, offer.getId());
            });
        } catch (DataIntegrityViolationException ex) {
            // Last-line DB constraint safety net (uq_offers_one_accepted_per_order / chk_rider_capacity)
            throw new ApiException(HttpStatus.CONFLICT, "DISPATCH_CONFLICT",
                    "Offer could not be accepted due to a concurrent assignment or capacity limit");
        }

        if (outcome instanceof AcceptOutcome.Accepted accepted) {
            // Post-commit Redis & realtime tracking updates
            queueService.cancelOfferTimeout(accepted.offerId());
            locationService.trackActiveOrderForRider(accepted.riderId(), accepted.order().getId());
            trackingPublisher.publishRiderAssigned(accepted.order());
            return accepted.payload();
        }
        if (outcome instanceof AcceptOutcome.ExpiredLate expiredLate) {
            queueService.cancelOfferTimeout(expiredLate.offerId());
            queueService.enqueueDispatch(expiredLate.orderId(), "late_accept_expired");
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED",
                    "Offer expired after the 30-second acceptance window and has been reassigned");
        }
        AcceptOutcome.Rejected rejected = (AcceptOutcome.Rejected) outcome;
        throw new ApiException(rejected.status(), rejected.code(), rejected.message(), rejected.details());
    }

    public Map<String, Object> declineOffer(AuthenticatedUser actor, UUID riderId, UUID offerId) {
        enforceRiderAccess(actor, riderId);
        UUID reenqueueOrderId = transactionTemplate.execute(tx -> {
            DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));
            if (!offer.getRiderId().equals(riderId)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer does not belong to rider " + riderId);
            }
            if (offer.getStatus() != OfferStatus.PENDING) {
                throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING",
                        "Offer is already " + offer.getStatus());
            }
            offer.setStatus(OfferStatus.DECLINED);
            offer.setRespondedAt(Instant.now());
            offerRepository.save(offer);
            return offer.getOrderId();
        });

        queueService.cancelOfferTimeout(offerId);
        if (reenqueueOrderId != null) {
            queueService.enqueueDispatch(reenqueueOrderId, "offer_declined");
        }
        return Map.of("offer_id", offerId, "order_id", reenqueueOrderId, "status", OfferStatus.DECLINED.name());
    }

    /**
     * Called by the 30s timeout worker & DB fallback sweeper.
     * Locks the offer row with SELECT ... FOR UPDATE so it never races with acceptOffer.
     */
    public void expireOfferIfPending(UUID offerId) {
        UUID orderToRedispatch = transactionTemplate.execute(tx -> {
            DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId).orElse(null);
            if (offer == null || offer.getStatus() != OfferStatus.PENDING) {
                return null; // Already accepted, declined, or expired
            }
            Instant now = Instant.now();
            if (offer.getExpiresAt().isAfter(now)) {
                // Fired slightly early; reschedule accurately
                queueService.scheduleOfferTimeout(offer.getId(), offer.getExpiresAt());
                return null;
            }
            offer.setStatus(OfferStatus.EXPIRED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            log.info("Offer {} for order {} (rider {}) expired after timeout; re-dispatching",
                    offer.getId(), offer.getOrderId(), offer.getRiderId());
            return offer.getOrderId();
        });

        if (orderToRedispatch != null) {
            queueService.enqueueDispatch(orderToRedispatch, "offer_expired");
        }
    }

    private void enforceRiderAccess(AuthenticatedUser actor, UUID riderId) {
        if (actor.role() != Role.ADMIN && !(actor.role() == Role.RIDER && actor.id().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Riders may only access or respond to their own offers");
        }
    }
}
