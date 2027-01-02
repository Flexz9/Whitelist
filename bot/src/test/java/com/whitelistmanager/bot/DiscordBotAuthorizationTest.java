package com.whitelistmanager.bot;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordBotAuthorizationTest {
    @Test
    void onlyConfiguredAdminRoleIsAuthorized() {
        assertTrue(DiscordBot.hasAdminRole(Set.of("member", "admin"), "admin"));
        assertFalse(DiscordBot.hasAdminRole(Set.of("member", "moderator"), "admin"));
        assertFalse(DiscordBot.hasAdminRole(Set.of("admin"), null));
    }
}
