package com.whitelistmanager.bot;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApplicationPolicyTest {
    @Test
    void roundsStaffThresholdUp() {
        assertEquals(7, ApplicationPolicy.requiredApprovals(10));
        assertEquals(3, ApplicationPolicy.requiredApprovals(4));
    }

    @Test
    void approvesAtSeventyPercent() {
        assertTrue(ApplicationPolicy.isApproved(7, 10));
        assertFalse(ApplicationPolicy.isApproved(6, 10));
    }

    @Test
    void detectsImpossibleApplications() {
        assertTrue(ApplicationPolicy.impossible(3, 6, 10));
        assertFalse(ApplicationPolicy.impossible(7, 0, 10));
    }

    @Test
    void doesNotAutoApproveDeprecatedMigrationForStaffRevokedLinks() {
        assertTrue(ApplicationPolicy.shouldAutoApproveDeprecatedMigration(true, false));
        assertFalse(ApplicationPolicy.shouldAutoApproveDeprecatedMigration(true, true));
        assertFalse(ApplicationPolicy.shouldAutoApproveDeprecatedMigration(false, false));
    }

    @Test
    void canStillReachApprovalWithRemainingStaff() {
        assertTrue(ApplicationPolicy.canStillReachApproval(6, 10));
        assertTrue(ApplicationPolicy.canStillReachApproval(4, 10));
    }

    @Test
    void countsUniqueStaffAcrossRoles() {
        assertEquals(3, ApplicationPolicy.countUnique(Set.of("1", "2"), Set.of("2", "3")));
    }
}
