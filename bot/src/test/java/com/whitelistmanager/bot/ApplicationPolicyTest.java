package com.whitelistmanager.bot;

import org.junit.jupiter.api.Test;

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
    void doesNotApproveWhenApplicantIsNotAGuildMember() {
        assertFalse(ApplicationPolicy.isApproved(10, 10, false));
        assertTrue(ApplicationPolicy.isApproved(7, 10, true));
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

}
