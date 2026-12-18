package dev.jjs.payment;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CheckoutController {
    private final CheckoutConfiguration.Checkout checkout;

    CheckoutController(CheckoutConfiguration.Checkout checkout) {
        this.checkout = checkout;
    }

    @GetMapping("/api/checkout")
    CheckoutConfiguration.Checkout checkout() {
        return checkout;
    }
}
