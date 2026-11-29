package com.example.mcp.service;

import com.example.mcp.dto.RefundApprovalDto;
import com.example.mcp.dto.RefundResponseDto;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Human approval for refunds above a threshold: the agent can request one, only a person can approve it.
 *
 * <p>Separation of duties is enforced here, not left to the client: approving needs the
 * {@code payments:approve} scope, which agent clients do not get, the approver must be in the same tenant,
 * and the person (or client) that requested a refund can never approve it. Requests are keyed by tenant and
 * idempotency key, so an agent retrying the same refund gets the same request back instead of a new one.
 *
 * <p>Requests are held in memory (demo). A real deployment would store them durably, for example in the
 * same database as the payment ledger.
 */
@Service
public class RefundApprovalService {

    public enum Status { PENDING, APPROVED, REJECTED, EXPIRED }

    /** Why an approval decision was refused. */
    public enum DecisionError { NOT_FOUND, SELF_APPROVAL, NOT_PENDING }

    public record Decision(RefundApprovalDto approval, DecisionError error) {}

    private record Request(String approvalId, String tenantId, String idempotencyKey, String orderId,
                           BigDecimal amount, String requestedBy, Instant requestedAt, Status status,
                           String decidedBy, String refundId, String reason) {
        Request decide(Status newStatus, String by, String newRefundId, String newReason) {
            return new Request(approvalId, tenantId, idempotencyKey, orderId, amount, requestedBy, requestedAt,
                    newStatus, by, newRefundId, newReason);
        }

        RefundApprovalDto toDto() {
            return new RefundApprovalDto(approvalId, status.name(), orderId, amount, requestedBy, requestedAt,
                    decidedBy, refundId, reason);
        }
    }

    private final Map<String, Request> byKey = new ConcurrentHashMap<>();
    private final PaymentDomainService payments;
    private final BigDecimal threshold;
    private final Duration ttl;
    private final Clock clock;

    @Autowired
    public RefundApprovalService(PaymentDomainService payments,
                                 @Value("${mcp.refunds.approval-threshold:100.00}") BigDecimal threshold,
                                 @Value("${mcp.refunds.approval-ttl:24h}") Duration ttl) {
        this(payments, threshold, ttl, Clock.systemUTC());
    }

    RefundApprovalService(PaymentDomainService payments, BigDecimal threshold, Duration ttl, Clock clock) {
        this.payments = payments;
        this.threshold = threshold;
        this.ttl = ttl;
        this.clock = clock;
    }

    public boolean needsApproval(BigDecimal amount) {
        return amount.compareTo(threshold) > 0;
    }

    public BigDecimal threshold() {
        return threshold;
    }

    /**
     * Creates the approval request, or returns what happened to the existing one for this key:
     * still pending, the issued refund once approved, or an error if the key was used for another refund.
     */
    public RefundResponseDto requestOrGet(String tenantId, String idempotencyKey, String orderId, BigDecimal amount,
                                          String requestedBy) {
        Request request = byKey.compute(tenantId + ":" + idempotencyKey, (key, existing) -> {
            if (existing != null && existing.status() != Status.EXPIRED && !isExpired(existing)) {
                return existing;
            }
            return new Request("APR-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), tenantId,
                    idempotencyKey, orderId, amount, requestedBy, clock.instant(), Status.PENDING, null, null, null);
        });
        if (!request.orderId().equals(orderId) || request.amount().compareTo(amount) != 0) {
            return RefundResponseDto.error("ERR_IDEMPOTENCY_KEY_REUSED",
                    "This idempotencyKey was already used for a different order or amount.",
                    "Use a new idempotencyKey only for a new refund; reuse a key only to retry the same refund.");
        }
        return switch (request.status()) {
            case PENDING, EXPIRED -> RefundResponseDto.approvalRequired(request.approvalId(), orderId, amount, threshold);
            case APPROVED -> payments.getExistingRefundByIdempotencyKey(tenantId, idempotencyKey);
            case REJECTED -> RefundResponseDto.error("ERR_REFUND_REJECTED",
                    "A human approver rejected this refund" + (request.reason() == null ? "." : ": " + request.reason()),
                    "Do not retry. Tell the customer and hand off to a human agent if they disagree.");
        };
    }

    /** One request, only within the caller's tenant (another tenant's id looks like an unknown id). */
    public Optional<RefundApprovalDto> find(String tenantId, String approvalId) {
        return lookup(tenantId, approvalId).map(r -> refreshed(r).toDto());
    }

    public List<RefundApprovalDto> pending(String tenantId) {
        return byKey.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .map(this::refreshed)
                .filter(r -> r.status() == Status.PENDING)
                .sorted(Comparator.comparing(Request::requestedAt))
                .map(Request::toDto)
                .toList();
    }

    public Decision approve(String tenantId, String approvalId, String approver) {
        return decide(tenantId, approvalId, approver, true, null);
    }

    public Decision reject(String tenantId, String approvalId, String approver, String reason) {
        return decide(tenantId, approvalId, approver, false, reason);
    }

    private Decision decide(String tenantId, String approvalId, String approver, boolean approve, String reason) {
        Optional<Request> found = lookup(tenantId, approvalId);
        if (found.isEmpty()) {
            return new Decision(null, DecisionError.NOT_FOUND);
        }
        String key = tenantId + ":" + found.get().idempotencyKey();
        DecisionError[] error = {null};
        Request decided = byKey.computeIfPresent(key, (k, current) -> {
            current = refreshed(current);
            if (current.status() != Status.PENDING) {
                error[0] = DecisionError.NOT_PENDING;
                return current;
            }
            if (current.requestedBy().equals(approver)) {
                error[0] = DecisionError.SELF_APPROVAL;
                return current;
            }
            if (!approve) {
                return current.decide(Status.REJECTED, approver, null, reason);
            }
            // The payment service is idempotent on (tenant, idempotency key), so an approval can never pay twice.
            RefundResponseDto refund = payments.processRefund(tenantId, current.orderId(), current.amount(),
                    current.idempotencyKey());
            return current.decide(Status.APPROVED, approver, refund.refundId(), null);
        });
        return new Decision(decided == null ? null : decided.toDto(), error[0]);
    }

    private Optional<Request> lookup(String tenantId, String approvalId) {
        return byKey.values().stream()
                .filter(r -> r.tenantId().equals(tenantId) && r.approvalId().equals(approvalId))
                .findFirst();
    }

    private Request refreshed(Request request) {
        return request.status() == Status.PENDING && isExpired(request)
                ? request.decide(Status.EXPIRED, null, null, "not approved within " + ttl)
                : request;
    }

    private boolean isExpired(Request request) {
        return request.status() == Status.PENDING && request.requestedAt().plus(ttl).isBefore(clock.instant());
    }
}
