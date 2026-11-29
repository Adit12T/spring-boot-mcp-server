package com.example.mcp.dto;

import java.math.BigDecimal;
import java.time.Instant;

/** A refund waiting for, or decided by, a human approver. */
public record RefundApprovalDto(
    String approvalId,
    String status,
    String orderId,
    BigDecimal amount,
    String requestedBy,
    Instant requestedAt,
    String decidedBy,
    String refundId,
    String reason
) {}
