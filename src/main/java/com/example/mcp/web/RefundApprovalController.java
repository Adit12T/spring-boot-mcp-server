package com.example.mcp.web;

import com.example.mcp.audit.AuditEvent;
import com.example.mcp.audit.AuditSink;
import com.example.mcp.audit.ToolCallAspect;
import com.example.mcp.dto.RefundApprovalDto;
import com.example.mcp.dto.ToolErrorDto;
import com.example.mcp.security.CallerContext;
import com.example.mcp.service.RefundApprovalService;
import com.example.mcp.service.RefundApprovalService.Decision;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The human side of refund approval. This is a plain REST API, not an MCP tool, so an agent never even
 * sees an "approve" action, and it needs the {@code payments:approve} scope, which no agent client is given.
 */
@RestController
@RequestMapping("/approvals/refunds")
@PreAuthorize("hasAuthority('SCOPE_payments:approve')")
public class RefundApprovalController {

    public record RejectRequest(String reason) {}

    private final RefundApprovalService approvals;
    private final AuditSink audit;

    public RefundApprovalController(RefundApprovalService approvals, AuditSink audit) {
        this.approvals = approvals;
        this.audit = audit;
    }

    @GetMapping
    public List<RefundApprovalDto> pending() {
        return approvals.pending(CallerContext.current().tenantId());
    }

    @PostMapping("/{approvalId}/approve")
    public ResponseEntity<Object> approve(@PathVariable String approvalId) {
        CallerContext caller = CallerContext.current();
        return respond("approve_refund", approvalId, caller,
                approvals.approve(caller.tenantId(), approvalId, caller.subject()));
    }

    @PostMapping("/{approvalId}/reject")
    public ResponseEntity<Object> reject(@PathVariable String approvalId, @RequestBody(required = false) RejectRequest body) {
        CallerContext caller = CallerContext.current();
        String reason = body == null || body.reason() == null || body.reason().isBlank() ? null : body.reason().trim();
        return respond("reject_refund", approvalId, caller,
                approvals.reject(caller.tenantId(), approvalId, caller.subject(), reason));
    }

    private ResponseEntity<Object> respond(String action, String approvalId, CallerContext caller, Decision decision) {
        AuditEvent.Outcome outcome = decision.error() == null ? AuditEvent.Outcome.SUCCESS
                : decision.error() == RefundApprovalService.DecisionError.SELF_APPROVAL ? AuditEvent.Outcome.DENIED
                : AuditEvent.Outcome.TOOL_ERROR;
        audit.record(new AuditEvent(UUID.randomUUID().toString(), action, caller.subject(), caller.tenantId(),
                caller.clientId(), ToolCallAspect.hash(new Object[]{approvalId}), outcome, 0));
        if (decision.error() == null) {
            return ResponseEntity.ok(decision.approval());
        }
        return switch (decision.error()) {
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "ERR_APPROVAL_NOT_FOUND", "No approval request with this id for your tenant.");
            case SELF_APPROVAL -> error(HttpStatus.FORBIDDEN, "ERR_SELF_APPROVAL", "The requester of a refund cannot approve or reject it.");
            case NOT_PENDING -> ResponseEntity.status(HttpStatus.CONFLICT).body(decision.approval());
        };
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new ToolErrorDto(code, message, null));
    }
}
