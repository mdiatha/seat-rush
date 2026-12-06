package com.seatrush.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class CheckoutController {

    record CheckoutRequest(@NotNull Long seatId, @NotBlank @Size(max = 64) String holderId) {
    }

    private final CheckoutService checkout;
    private final OrderService orders;

    CheckoutController(CheckoutService checkout, OrderService orders) {
        this.checkout = checkout;
        this.orders = orders;
    }

    /**
     * POST /api/checkout   header Idempotency-Key: &lt;uuid you generate once per purchase&gt;
     * body: {"seatId": 1, "holderId": "user-42"}
     *
     * 201 confirmed, 202 payment pending (poll the order), 402 declined, 409 conflict,
     * 422 key reused for a different request. Replayed responses carry Idempotent-Replayed: true.
     */
    @PostMapping("/checkout")
    ResponseEntity<String> checkout(@RequestHeader("Idempotency-Key") @Size(min = 8, max = 100) String key,
                                    @Valid @RequestBody CheckoutRequest request) {
        CheckoutService.Reply reply = checkout.checkout(request.holderId(), key, request.seatId());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(reply.status())
                .contentType(MediaType.APPLICATION_JSON);
        if (reply.replayed()) {
            builder.header("Idempotent-Replayed", "true");
        }
        return builder.body(reply.body());
    }

    /** GET /api/orders/{id}: poll here after a 202. */
    @GetMapping("/orders/{id}")
    CheckoutService.OrderResponse order(@PathVariable long id) {
        return orders.find(id)
                .map(CheckoutService.OrderResponse::of)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order " + id + " not found"));
    }
}
