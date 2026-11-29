package com.devrelay.mock.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Snapshot of every effect the mock services have applied. */
public record Ledger(
        List<Charge> charges,
        List<Refund> refunds,
        List<Reservation> reservations,
        List<Release> releases,
        List<Shipment> shipments,
        int duplicatesPrevented) {

    public record Charge(String paymentId, String orderId, BigDecimal amount, String status, String idempotencyKey,
                         Instant at) {
    }

    public record Refund(String refundId, String paymentId, String idempotencyKey, Instant at) {
    }

    public record Reservation(String reservationId, String orderId, String idempotencyKey, Instant at) {
    }

    public record Release(String reservationId, String idempotencyKey, Instant at) {
    }

    public record Shipment(String shipmentId, String orderId, String idempotencyKey, Instant at) {
    }
}
