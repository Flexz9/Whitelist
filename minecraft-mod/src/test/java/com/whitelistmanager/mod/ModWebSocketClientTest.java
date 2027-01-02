package com.whitelistmanager.mod;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModWebSocketClientTest {
    private ModWebSocketClient client;

    @AfterEach
    void closeClient() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void parsesWhitelistFullSyncIntoSharedEntries() {
        var entries = ModWebSocketClient.parseWhitelistSync("""
                {
                  "type": "whitelist_full_sync",
                  "instanceId": "c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8",
                  "payload": {
                    "entries": [
                      {
                        "minecraftUuid": "c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8",
                        "minecraftName": "Steve",
                        "active": true
                      }
                    ]
                  }
                }
                """).orElseThrow();

        assertEquals(1, entries.size());
        assertEquals("Steve", entries.getFirst().minecraftName());
        assertTrue(entries.getFirst().active());
    }

    @Test
    void ignoresOtherProtocolMessages() {
        assertTrue(ModWebSocketClient.parseWhitelistSync("""
                {"type":"chat","payload":{"content":"hello"}}
                """).isEmpty());
    }

    @Test
    void parsesWhitelistAddAndRemoveForOneEntry() {
        var added = ModWebSocketClient.parseWhitelistAdd("""
                {"type":"whitelist_add","payload":{
                  "minecraftUuid":"c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8",
                  "minecraftName":"Steve","active":true
                }}
                """).orElseThrow();
        var removed = ModWebSocketClient.parseWhitelistRemove("""
                {"type":"whitelist_remove","payload":{
                  "minecraftUuid":"c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8",
                  "minecraftName":"Steve","active":false
                }}
                """).orElseThrow();

        assertEquals("Steve", added.minecraftName());
        assertTrue(added.active());
        assertEquals(added.minecraftUuid(), removed.minecraftUuid());
        assertFalse(removed.active());
    }

    @Test
    void reconnectDelayGrowsAndIsCapped() {
        assertEquals(5, ModWebSocketClient.retryDelaySeconds(5, 1, false));
        assertEquals(10, ModWebSocketClient.retryDelaySeconds(5, 2, false));
        assertEquals(300, ModWebSocketClient.retryDelaySeconds(5, 10, false));
    }

    @Test
    void rejectedTokenUsesLongerReconnectDelay() {
        assertEquals(60, ModWebSocketClient.retryDelaySeconds(5, 1, true));
        assertEquals(120, ModWebSocketClient.retryDelaySeconds(5, 2, true));
    }

    @Test
    void closeCode4401UsesRejectedTokenBackoff() throws ReflectiveOperationException {
        client = createClient();
        WebSocket socket = stubSocket();
        client.onOpen(socket);

        client.onClose(socket, 4401, "invalid token");

        long remainingDelay = nextAttemptNanos(client) - System.nanoTime();
        assertTrue(remainingDelay > 59_000_000_000L);
        assertTrue(remainingDelay <= 60_000_000_000L);
    }

    @Test
    void openingDoesNotResetFailuresUntilTheBotSendsAMessage() throws ReflectiveOperationException {
        client = createClient();
        WebSocket firstSocket = stubSocket();
        client.onOpen(firstSocket);
        client.onClose(firstSocket, WebSocket.NORMAL_CLOSURE, "disconnected");

        WebSocket secondSocket = stubSocket();
        assertNotSame(firstSocket, secondSocket);
        client.onOpen(secondSocket);
        assertEquals(1, consecutiveFailures(client));

        client.onText(secondSocket, "{\"type\":\"chat\"}", true);
        assertEquals(0, consecutiveFailures(client));
    }

    @Test
    void heartbeatExpiresOnlyAfterAnOutstandingPingTimesOut() {
        long tenSeconds = 10_000_000_000L;

        assertFalse(ModWebSocketClient.heartbeatExpired(0, tenSeconds * 2));
        assertFalse(ModWebSocketClient.heartbeatExpired(1_000L, tenSeconds));
        assertTrue(ModWebSocketClient.heartbeatExpired(1_000L, tenSeconds + 1_000L));
    }

    private static ModWebSocketClient createClient() {
        return new ModWebSocketClient("ws://localhost", "token", 5, ignored -> {
        }, ignored -> {
        }, ignored -> {
        });
    }

    private static WebSocket stubSocket() {
        return (WebSocket) java.lang.reflect.Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> method.getName().equals("sendClose")
                        ? CompletableFuture.completedFuture(null)
                        : null
        );
    }

    private static int consecutiveFailures(ModWebSocketClient client) throws ReflectiveOperationException {
        Field field = ModWebSocketClient.class.getDeclaredField("consecutiveFailures");
        field.setAccessible(true);
        return ((AtomicInteger) field.get(client)).get();
    }

    private static long nextAttemptNanos(ModWebSocketClient client) throws ReflectiveOperationException {
        Field field = ModWebSocketClient.class.getDeclaredField("nextAttemptNanos");
        field.setAccessible(true);
        return field.getLong(client);
    }
}
