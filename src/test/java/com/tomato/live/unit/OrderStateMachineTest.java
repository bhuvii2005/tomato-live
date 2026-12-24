package com.tomato.live.unit;

import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderStateMachine;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.orders.PaymentStatus;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OrderStateMachineTest {

    private final OrderStateMachine sm = new OrderStateMachine();

    @Test
    void rejectsAcceptBeforePaymentSucceeds() {
        OrderEntity order = baseOrder(OrderStatus.PLACED, PaymentStatus.PENDING, null);
        ApiException ex = assertThrows(ApiException.class,
                () -> sm.validateTransition(order, OrderStatus.ACCEPTED, Role.RESTAURANT));
        assertEquals("PAYMENT_REQUIRED", ex.getCode());
    }

    @Test
    void allowsFullLegalLifecycle() {
        OrderEntity order = baseOrder(OrderStatus.PLACED, PaymentStatus.PAID, null);
        assertDoesNotThrow(() -> sm.validateTransition(order, OrderStatus.ACCEPTED, Role.RESTAURANT));

        order.setStatus(OrderStatus.ACCEPTED);
        assertDoesNotThrow(() -> sm.validateTransition(order, OrderStatus.READY, Role.RESTAURANT));

        order.setStatus(OrderStatus.READY);
        order.setRiderId(UUID.randomUUID());
        assertDoesNotThrow(() -> sm.validateTransition(order, OrderStatus.PICKED_UP, Role.RIDER));

        order.setStatus(OrderStatus.PICKED_UP);
        assertDoesNotThrow(() -> sm.validateTransition(order, OrderStatus.DELIVERED, Role.RIDER));
    }

    @Test
    void rejectsIllegalStateSkipsAndBackwardTransitions() {
        OrderEntity placed = baseOrder(OrderStatus.PLACED, PaymentStatus.PAID, null);
        assertEquals("INVALID_STATE_TRANSITION",
                assertThrows(ApiException.class, () -> sm.validateTransition(placed, OrderStatus.READY, Role.RESTAURANT)).getCode());
        assertEquals("INVALID_STATE_TRANSITION",
                assertThrows(ApiException.class, () -> sm.validateTransition(placed, OrderStatus.DELIVERED, Role.ADMIN)).getCode());

        OrderEntity pickedUp = baseOrder(OrderStatus.PICKED_UP, PaymentStatus.PAID, UUID.randomUUID());
        assertEquals("INVALID_STATE_TRANSITION",
                assertThrows(ApiException.class, () -> sm.validateTransition(pickedUp, OrderStatus.CANCELLED, Role.CUSTOMER)).getCode());
        assertEquals("INVALID_STATE_TRANSITION",
                assertThrows(ApiException.class, () -> sm.validateTransition(pickedUp, OrderStatus.READY, Role.ADMIN)).getCode());

        OrderEntity delivered = baseOrder(OrderStatus.DELIVERED, PaymentStatus.PAID, UUID.randomUUID());
        assertEquals("INVALID_STATE_TRANSITION",
                assertThrows(ApiException.class, () -> sm.validateTransition(delivered, OrderStatus.CANCELLED, Role.ADMIN)).getCode());
    }

    @Test
    void rejectsPickupWithoutAssignedRider() {
        OrderEntity ready = baseOrder(OrderStatus.READY, PaymentStatus.PAID, null);
        ApiException ex = assertThrows(ApiException.class,
                () -> sm.validateTransition(ready, OrderStatus.PICKED_UP, Role.RIDER));
        assertEquals("NO_RIDER_ASSIGNED", ex.getCode());
    }

    @Test
    void enforcesRolePermissionsPerTransition() {
        OrderEntity accepted = baseOrder(OrderStatus.ACCEPTED, PaymentStatus.PAID, null);
        ApiException ex = assertThrows(ApiException.class,
                () -> sm.validateTransition(accepted, OrderStatus.READY, Role.CUSTOMER));
        assertEquals("FORBIDDEN", ex.getCode());
    }

    private OrderEntity baseOrder(OrderStatus status, PaymentStatus paymentStatus, UUID riderId) {
        OrderEntity o = new OrderEntity();
        o.setId(UUID.randomUUID());
        o.setStatus(status);
        o.setPaymentStatus(paymentStatus);
        o.setRiderId(riderId);
        return o;
    }
}
