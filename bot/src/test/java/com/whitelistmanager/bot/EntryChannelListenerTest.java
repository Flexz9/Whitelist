package com.whitelistmanager.bot;

import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.IPermissionHolder;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class EntryChannelListenerTest {
    @Test
    void connectedChatOverridesSharePermissionsAndPutBotFirst() {
        IPermissionHolder bot = permissionHolder();
        IPermissionHolder everyone = permissionHolder();
        IPermissionHolder whitelist = permissionHolder();
        IPermissionHolder connectedChat = permissionHolder();

        var overrides = EntryChannelListener.connectedChatPermissionOverrides(
                bot, everyone, whitelist, connectedChat);

        assertEquals(4, overrides.size());
        assertSame(bot, overrides.get(0).holder());
        assertEquals(List.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY),
                overrides.get(0).allowed());
        assertEquals(List.of(), overrides.get(0).denied());

        assertSame(everyone, overrides.get(1).holder());
        assertEquals(List.of(), overrides.get(1).allowed());
        assertEquals(List.of(Permission.VIEW_CHANNEL), overrides.get(1).denied());

        assertSame(whitelist, overrides.get(2).holder());
        assertEquals(List.of(), overrides.get(2).allowed());
        assertEquals(List.of(Permission.VIEW_CHANNEL), overrides.get(2).denied());

        assertSame(connectedChat, overrides.get(3).holder());
        assertEquals(overrides.get(0).allowed(), overrides.get(3).allowed());
        assertEquals(List.of(), overrides.get(3).denied());
    }

    private static IPermissionHolder permissionHolder() {
        return (IPermissionHolder) Proxy.newProxyInstance(
                IPermissionHolder.class.getClassLoader(),
                new Class<?>[]{IPermissionHolder.class},
                (proxy, method, args) -> null);
    }
}
