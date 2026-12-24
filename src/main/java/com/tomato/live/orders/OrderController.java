package com.tomato.live.orders;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.SecurityContextHelper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Idempotent order creation, retrieval, and strict state machine transitions")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Create an order idempotently (supports Idempotency-Key header)")
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @Parameter(description = "Idempotency key to prevent duplicate orders on retry")
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest req) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        OrderService.CreateOrderResult result = orderService.createOrder(actor, idempotencyKey, req);
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status)
                .header("Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Fetch order details including live rider coordinates and dynamic ETA")
    public ResponseEntity<OrderDtos.OrderResponse> getOrder(@PathVariable UUID id) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(orderService.getOrder(actor, id));
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order status following strict state machine and RBAC rules")
    public ResponseEntity<OrderDtos.OrderResponse> updateStatus(
            @PathVariable UUID id,
            @Valid @RequestBody OrderDtos.UpdateOrderStatusRequest req) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(orderService.updateStatus(actor, id, req));
    }
}
