package com.whitelistmanager.bot;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordBotAuthorizationTest {
    @Test
    void onlyConfiguredAdminRoleIsAuthorized() {
        assertTrue(DiscordBot.hasAdminRole(Set.of("member", "admin"), "admin"));
        assertFalse(DiscordBot.hasAdminRole(Set.of("member", "moderator"), "admin"));
        assertFalse(DiscordBot.hasAdminRole(Set.of("admin"), null));
    }

    @Test
    void applicationButtonsShowVoteCountsAndCanBeDisabled() {
        UUID applicationId = UUID.randomUUID();

        var buttons = DiscordBot.applicationVoteButtons(applicationId, 3, 2, false);
        assertEquals("Approve (3)", buttons.get(0).getLabel());
        assertEquals("Reject (2)", buttons.get(1).getLabel());
        assertFalse(buttons.get(0).isDisabled());

        var closedButtons = DiscordBot.applicationVoteButtons(applicationId, 3, 2, true);
        assertTrue(closedButtons.get(0).isDisabled());
        assertTrue(closedButtons.get(1).isDisabled());
    }
}
