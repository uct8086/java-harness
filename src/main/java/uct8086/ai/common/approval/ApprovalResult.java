package uct8086.ai.common.approval;

/**
 * Outcome of a tool-approval request. Only {@link ApprovalStatus#APPROVED} allows the
 * tool to execute; every other status is a fail-closed denial with a user-facing message.
 */
public record ApprovalResult(ApprovalStatus status, String message, String approvalId) {

    public boolean approved() {
        return status == ApprovalStatus.APPROVED;
    }

    public static ApprovalResult approved(String approvalId) {
        return new ApprovalResult(ApprovalStatus.APPROVED, "已批准执行工具", approvalId);
    }

    public static ApprovalResult denied(String approvalId, String message) {
        return new ApprovalResult(ApprovalStatus.DENIED, message, approvalId);
    }

    public static ApprovalResult timeout(String approvalId, String message) {
        return new ApprovalResult(ApprovalStatus.TIMEOUT, message, approvalId);
    }

    public static ApprovalResult cancelled(String approvalId, String message) {
        return new ApprovalResult(ApprovalStatus.CANCELLED, message, approvalId);
    }

    /** No interactive approval channel or approval service available: fail closed. */
    public static ApprovalResult unavailable(String message) {
        return new ApprovalResult(ApprovalStatus.DENIED, message, null);
    }
}
