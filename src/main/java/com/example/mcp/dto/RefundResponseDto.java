package com.example.mcp.dto;

import java.math.BigDecimal;

/**
 * Result of a refund request. {@code success} means money moved. {@code APPROVAL_REQUIRED} is not a failure:
 * the refund is waiting for a person, and {@code approvalId} says which request to check.
 */
public record RefundResponseDto(
    boolean success,
    String refundId,
    String orderId,
    BigDecimal refundedAmount,
    String errorCode,
    String errorMessage,
    String recoveryHint,
    String approvalId
) implements ToolResult {
    public static RefundResponseDto ok(String refundId, String orderId, BigDecimal amount) {
        return new RefundResponseDto(true, refundId, orderId, amount, null, null, null, null);
    }

    public static RefundResponseDto error(String errorCode, String errorMessage, String recoveryHint) {
        return new RefundResponseDto(false, null, null, null, errorCode, errorMessage, recoveryHint, null);
    }

    public static RefundResponseDto approvalRequired(String approvalId, String orderId, BigDecimal amount,
                                                     BigDecimal threshold) {
        return new RefundResponseDto(false, null, orderId, amount, "APPROVAL_REQUIRED",
            "Refunds above $" + threshold + " need a human approver. No money has moved yet.",
            "Tell the user that approval " + approvalId + " is waiting for a person. Check it with "
                + "get_refund_approval; do not create a new request or split the amount.",
            approvalId);
    }
}
