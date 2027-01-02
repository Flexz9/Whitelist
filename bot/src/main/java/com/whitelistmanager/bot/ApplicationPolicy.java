package com.whitelistmanager.bot;

public final class ApplicationPolicy {
    private static final double APPROVAL_FRACTION = 0.70;

    private ApplicationPolicy() {
    }

    public static boolean isApproved(int approvals, int staffCount) {
        return staffCount > 0
                && ((double) approvals / (double) staffCount) >= APPROVAL_FRACTION;
    }

    public static boolean isApproved(int approvals, int staffCount, boolean applicantIsGuildMember) {
        return applicantIsGuildMember && isApproved(approvals, staffCount);
    }

    public static int requiredApprovals(int staffCount) {
        return (int) Math.ceil(staffCount * APPROVAL_FRACTION);
    }

    public static boolean impossible(int approvalCount, int rejectionCount, int staffCount) {
        int remainingVotes = staffCount - approvalCount - rejectionCount;
        return approvalCount + remainingVotes < requiredApprovals(staffCount);
    }

    public static boolean shouldAutoApproveDeprecatedMigration(boolean hasDeprecatedRole,
                                                               boolean staffRevoked) {
        return hasDeprecatedRole && !staffRevoked;
    }

}
