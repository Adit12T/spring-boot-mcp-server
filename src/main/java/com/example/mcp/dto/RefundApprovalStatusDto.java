package com.example.mcp.dto;

/** Result of the get_refund_approval tool. */
public record RefundApprovalStatusDto(boolean success, RefundApprovalDto approval, ToolErrorDto error)
    implements ToolResult {

    public static RefundApprovalStatusDto ok(RefundApprovalDto approval) {
        return new RefundApprovalStatusDto(true, approval, null);
    }

    public static RefundApprovalStatusDto error(String errorCode, String errorMessage, String recoveryHint) {
        return new RefundApprovalStatusDto(false, null, new ToolErrorDto(errorCode, errorMessage, recoveryHint));
    }
}
