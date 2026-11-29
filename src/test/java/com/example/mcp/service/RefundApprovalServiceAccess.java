package com.example.mcp.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;

/** Gives tests the package-private constructor that takes a clock. */
public final class RefundApprovalServiceAccess {

    private RefundApprovalServiceAccess() {}

    public static RefundApprovalService create(PaymentDomainService payments, BigDecimal threshold, Duration ttl,
                                               Clock clock) {
        return new RefundApprovalService(payments, threshold, ttl, clock);
    }
}
