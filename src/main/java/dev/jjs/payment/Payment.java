package dev.jjs.payment;

import java.time.Instant;
import java.util.UUID;

record Payment(UUID id, String orderId, String orderName, long amount, String paymentKey,
               Status status, Operation operation, UUID operationId, Instant startedAt, long version) {
    enum Status { READY, CONFIRMING, UNKNOWN, PAID, FAILED, CANCELING, CANCELED }
    enum Operation { CONFIRM, CANCEL }

    record Event(String operation, UUID operationId, Status previousStatus,
                 Status nextStatus, String resultCode, UUID traceId, Instant createdAt) {}
}
