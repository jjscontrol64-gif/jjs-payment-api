package dev.jjs.payment;

import org.springframework.http.HttpStatus;

class PaymentError extends RuntimeException {
    final HttpStatus status;
    final String code;

    PaymentError(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static PaymentError notFound() {
        return new PaymentError(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "주문을 찾을 수 없습니다.");
    }

    static PaymentError conflict() {
        return new PaymentError(HttpStatus.CONFLICT, "PAYMENT_CONFLICT", "결제 키 또는 주문 상태를 확인하세요.");
    }
}
