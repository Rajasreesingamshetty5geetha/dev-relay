package com.devrelay.mock.service;

import com.devrelay.mock.dto.ChargeRequest;
import com.devrelay.mock.dto.EmailRequest;
import com.devrelay.mock.dto.Ledger;
import com.devrelay.mock.dto.OrderRequest;
import com.devrelay.mock.dto.RefundRequest;
import com.devrelay.mock.dto.ReleaseRequest;
import com.devrelay.mock.dto.StoredResponse;
import com.devrelay.mock.exception.MockException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** The in-memory state of all simulated services: what was charged, reserved, shipped and undone. */
@Service
public class LedgerService {

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);

    private final Map<String, Ledger.Charge> payments = new ConcurrentHashMap<>();
    private final Map<String, Ledger.Reservation> reservationsById = new ConcurrentHashMap<>();
    private final Queue<Ledger.Charge> charges = new ConcurrentLinkedQueue<>();
    private final Queue<Ledger.Refund> refunds = new ConcurrentLinkedQueue<>();
    private final Queue<Ledger.Reservation> reservations = new ConcurrentLinkedQueue<>();
    private final Queue<Ledger.Release> releases = new ConcurrentLinkedQueue<>();
    private final Queue<Ledger.Shipment> shipments = new ConcurrentLinkedQueue<>();

    public StoredResponse charge(ChargeRequest request, CallContext call) {
        String orderId = required(request.orderId(), "orderId");
        BigDecimal amount = request.amount();
        if (amount == null || amount.signum() <= 0) {
            throw MockException.badRequest("amount must be a positive number");
        }
        Ledger.Charge charge = new Ledger.Charge(newId("pay"), orderId, amount, "CAPTURED", call.idempotencyKey(),
                Instant.now());
        payments.put(charge.paymentId(), charge);
        charges.add(charge);
        log.info("Charge captured paymentId={} orderId={} amount={} {}", charge.paymentId(), orderId, amount,
                call.describe());
        return new StoredResponse(201, body("paymentId", charge.paymentId(), "status", charge.status()));
    }

    public StoredResponse refund(RefundRequest request, CallContext call) {
        String paymentId = required(request.paymentId(), "paymentId");
        if (!payments.containsKey(paymentId)) {
            throw MockException.notFound("PAYMENT_NOT_FOUND", "No payment " + paymentId);
        }
        Ledger.Refund refund = new Ledger.Refund(newId("ref"), paymentId, call.idempotencyKey(), Instant.now());
        refunds.add(refund);
        log.info("Refund issued refundId={} paymentId={} {}", refund.refundId(), paymentId, call.describe());
        return new StoredResponse(200, body("refundId", refund.refundId()));
    }

    public StoredResponse reserve(OrderRequest request, CallContext call) {
        String orderId = required(request.orderId(), "orderId");
        Ledger.Reservation reservation = new Ledger.Reservation(newId("res"), orderId, call.idempotencyKey(),
                Instant.now());
        reservationsById.put(reservation.reservationId(), reservation);
        reservations.add(reservation);
        log.info("Inventory reserved reservationId={} orderId={} {}", reservation.reservationId(), orderId,
                call.describe());
        return new StoredResponse(201, body("reservationId", reservation.reservationId()));
    }

    public StoredResponse release(ReleaseRequest request, CallContext call) {
        String reservationId = required(request.reservationId(), "reservationId");
        if (!reservationsById.containsKey(reservationId)) {
            throw MockException.notFound("RESERVATION_NOT_FOUND", "No reservation " + reservationId);
        }
        releases.add(new Ledger.Release(reservationId, call.idempotencyKey(), Instant.now()));
        log.info("Inventory released reservationId={} {}", reservationId, call.describe());
        return new StoredResponse(200, body("reservationId", reservationId, "status", "RELEASED"));
    }

    public StoredResponse ship(OrderRequest request, CallContext call) {
        String orderId = required(request.orderId(), "orderId");
        Ledger.Shipment shipment = new Ledger.Shipment(newId("shp"), orderId, call.idempotencyKey(), Instant.now());
        shipments.add(shipment);
        log.info("Shipment created shipmentId={} orderId={} {}", shipment.shipmentId(), orderId, call.describe());
        return new StoredResponse(201, body("shipmentId", shipment.shipmentId()));
    }

    public StoredResponse sendEmail(EmailRequest request, CallContext call) {
        String to = required(request.to(), "to");
        String subject = required(request.subject(), "subject");
        String messageId = newId("msg");
        log.info("Email accepted messageId={} to={} subject={} {}", messageId, to, subject, call.describe());
        return new StoredResponse(202, body("messageId", messageId, "status", "QUEUED"));
    }

    public Ledger snapshot(int duplicatesPrevented) {
        return new Ledger(List.copyOf(charges), List.copyOf(refunds), List.copyOf(reservations),
                List.copyOf(releases), List.copyOf(shipments), duplicatesPrevented);
    }

    public void reset() {
        payments.clear();
        reservationsById.clear();
        charges.clear();
        refunds.clear();
        reservations.clear();
        releases.clear();
        shipments.clear();
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw MockException.badRequest(field + " is required");
        }
        return value;
    }

    private static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static Map<String, Object> body(String... keyValues) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            body.put(keyValues[i], keyValues[i + 1]);
        }
        return body;
    }
}
