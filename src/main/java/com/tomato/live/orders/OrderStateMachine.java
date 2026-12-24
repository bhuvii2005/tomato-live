package com.tomato.live.orders;

import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;

/**
 * Enforces the legal order lifecycle:
 *   PLACED -> ACCEPTED (only if payment succeeded) -> READY -> PICKED_UP -> DELIVERED
 * Cancellation rules:
 *   PLACED -> CANCELLED (customer, restaurant, admin)
 *   ACCEPTED -> CANCELLED (customer, restaurant, admin)
 *   READY -> CANCELLED (restaurant, admin)
 *   PICKED_UP / DELIVERED / CANCELLED -> no further cancellation or backward transitions
 */
@Component
public class OrderStateMachine {

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(OrderStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(OrderStatus.PLACED, Set.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.ACCEPTED, Set.of(OrderStatus.READY, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.READY, Set.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.PICKED_UP, Set.of(OrderStatus.DELIVERED));
        ALLOWED_TRANSITIONS.put(OrderStatus.DELIVERED, Set.of());
        ALLOWED_TRANSITIONS.put(OrderStatus.CANCELLED, Set.of());
    }

    public void validateTransition(OrderEntity order, OrderStatus target, Role actorRole) {
        OrderStatus current = order.getStatus();

        if (!ALLOWED_TRANSITIONS.getOrDefault(current, Set.of()).contains(target)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_STATE_TRANSITION",
                    "Cannot transition order from " + current + " to " + target,
                    Map.of("current_status", current.name(), "requested_status", target.name())
            );
        }

        // Enforce role permissions per transition
        switch (target) {
            case ACCEPTED -> {
                requireRole(actorRole, Set.of(Role.RESTAURANT, Role.ADMIN), target);
                if (order.getPaymentStatus() != PaymentStatus.PAID) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "PAYMENT_REQUIRED",
                            "Order cannot be accepted before payment succeeds",
                            Map.of("payment_status", order.getPaymentStatus().name())
                    );
                }
            }
            case READY -> requireRole(actorRole, Set.of(Role.RESTAURANT, Role.ADMIN), target);
            case PICKED_UP -> {
                requireRole(actorRole, Set.of(Role.RIDER, Role.ADMIN), target);
                if (order.getRiderId() == null) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "NO_RIDER_ASSIGNED",
                            "Order cannot be picked up before a rider is assigned"
                    );
                }
            }
            case DELIVERED -> requireRole(actorRole, Set.of(Role.RIDER, Role.ADMIN), target);
            case CANCELLED -> {
                if (current == OrderStatus.READY) {
                    requireRole(actorRole, Set.of(Role.RESTAURANT, Role.ADMIN), target);
                } else {
                    requireRole(actorRole, Set.of(Role.CUSTOMER, Role.RESTAURANT, Role.ADMIN), target);
                }
            }
            default -> throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_STATE_TRANSITION",
                    "Unsupported target status " + target
            );
        }
    }

    private void requireRole(Role actorRole, Set<Role> allowed, OrderStatus target) {
        if (!allowed.contains(actorRole)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Role " + actorRole.name().toLowerCase() + " cannot transition order to " + target.name()
            );
        }
    }
}
