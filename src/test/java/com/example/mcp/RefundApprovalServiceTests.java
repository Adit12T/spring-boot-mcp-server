package com.example.mcp;

import com.example.mcp.dto.RefundResponseDto;
import com.example.mcp.service.PaymentDomainService;
import com.example.mcp.service.RefundApprovalService;
import com.example.mcp.service.RefundApprovalService.DecisionError;
import com.example.mcp.service.RefundApprovalServiceAccess;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Separation of duties, idempotency and expiry of refund approvals. */
class RefundApprovalServiceTests {

    private static final BigDecimal AMOUNT = new BigDecimal("250.00");
    private final MutableClock clock = new MutableClock();
    private final RefundApprovalService approvals = RefundApprovalServiceAccess.create(
            new PaymentDomainService(), new BigDecimal("100.00"), Duration.ofHours(24), clock);

    @Test
    void onlyAmountsAboveTheThresholdNeedApproval() {
        assertFalse(approvals.needsApproval(new BigDecimal("100.00")));
        assertTrue(approvals.needsApproval(new BigDecimal("100.01")));
    }

    @Test
    void requestMovesNoMoneyAndRetriesReturnTheSameRequest() {
        RefundResponseDto first = approvals.requestOrGet("t1", "key-00000001", "ORD-123456", AMOUNT, "agent-1");
        RefundResponseDto retry = approvals.requestOrGet("t1", "key-00000001", "ORD-123456", AMOUNT, "agent-1");

        assertFalse(first.success());
        assertNull(first.refundId());
        assertEquals("APPROVAL_REQUIRED", first.errorCode());
        assertEquals(first.approvalId(), retry.approvalId());
        assertEquals(1, approvals.pending("t1").size());
    }

    @Test
    void theRequesterCannotApproveButAnotherPersonCanAndTheAgentThenGetsTheRefund() {
        String id = approvals.requestOrGet("t1", "key-00000002", "ORD-123456", AMOUNT, "agent-1").approvalId();

        assertEquals(DecisionError.SELF_APPROVAL, approvals.approve("t1", id, "agent-1").error());
        var decision = approvals.approve("t1", id, "alice");
        assertNull(decision.error());
        assertEquals("APPROVED", decision.approval().status());
        assertEquals("alice", decision.approval().decidedBy());

        RefundResponseDto retry = approvals.requestOrGet("t1", "key-00000002", "ORD-123456", AMOUNT, "agent-1");
        assertTrue(retry.success());
        assertEquals(decision.approval().refundId(), retry.refundId());
        assertEquals(DecisionError.NOT_PENDING, approvals.approve("t1", id, "bob").error());
    }

    @Test
    void anotherTenantCannotSeeOrDecideTheRequest() {
        String id = approvals.requestOrGet("t1", "key-00000003", "ORD-123456", AMOUNT, "agent-1").approvalId();
        assertTrue(approvals.find("t2", id).isEmpty());
        assertEquals(DecisionError.NOT_FOUND, approvals.approve("t2", id, "mallory").error());
        assertTrue(approvals.pending("t2").isEmpty());
    }

    @Test
    void rejectionIsFinalAndReusingTheKeyForAnotherRefundIsRefused() {
        String id = approvals.requestOrGet("t1", "key-00000004", "ORD-123456", AMOUNT, "agent-1").approvalId();
        approvals.reject("t1", id, "alice", "duplicate claim");

        assertEquals("ERR_REFUND_REJECTED",
                approvals.requestOrGet("t1", "key-00000004", "ORD-123456", AMOUNT, "agent-1").errorCode());
        assertEquals("ERR_IDEMPOTENCY_KEY_REUSED",
                approvals.requestOrGet("t1", "key-00000004", "ORD-123456", new BigDecimal("300.00"), "agent-1").errorCode());
    }

    @Test
    void unapprovedRequestsExpire() {
        String id = approvals.requestOrGet("t1", "key-00000005", "ORD-123456", AMOUNT, "agent-1").approvalId();
        clock.advance(Duration.ofHours(25));

        assertEquals("EXPIRED", approvals.find("t1", id).orElseThrow().status());
        assertEquals(DecisionError.NOT_PENDING, approvals.approve("t1", id, "alice").error());
        String renewed = approvals.requestOrGet("t1", "key-00000005", "ORD-123456", AMOUNT, "agent-1").approvalId();
        assertFalse(id.equals(renewed), "an expired request is replaced by a new one");
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
