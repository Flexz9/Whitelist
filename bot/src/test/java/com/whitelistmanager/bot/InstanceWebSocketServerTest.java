package com.whitelistmanager.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.whitelistmanager.shared.WhitelistEntry;
import net.dv8tion.jda.api.JDA;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceWebSocketServerTest {
    private Database database;
    private InstanceWebSocketServer server;

    @BeforeEach
    void setUp() throws SQLException {
        String databaseName = UUID.randomUUID().toString().replace("-", "");
        database = new Database("jdbc:h2:mem:" + databaseName + ";DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = database.connection();
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE minecraft_instances (
                        id UUID PRIMARY KEY,
                        name VARCHAR(128) NOT NULL UNIQUE,
                        token_hash VARCHAR(128) NOT NULL,
                        online BOOLEAN NOT NULL DEFAULT FALSE,
                        last_seen_at TIMESTAMP
                    )
                    """);
            statement.execute("""
                    CREATE TABLE whitelist_links (
                        discord_user_id VARCHAR(64) NOT NULL,
                        minecraft_uuid UUID NOT NULL,
                        minecraft_name VARCHAR(16) NOT NULL,
                        active BOOLEAN NOT NULL,
                        updated_at TIMESTAMP
                    )
                    """);
        }

        BotConfig config = new BotConfig(
                "discord-token", "guild", null, null, null, null, null, null, null, null,
                "jdbc:h2:mem:" + databaseName, "sa", "", 0, "welcome", "rules"
        );
        server = new InstanceWebSocketServer(config, database, (JDA) null);
    }

    @AfterEach
    void tearDown() {
        database.close();
    }

    @Test
    void disconnectInstanceClosesOnlyTheMatchingAuthenticatedConnection() throws SQLException {
        UUID instanceId = UUID.randomUUID();
        insertInstance(instanceId, "survival", "instance-secret");
        AtomicReference<Object[]> closeArguments = new AtomicReference<>();
        WebSocket socket = webSocketProxy(closeArguments);
        ClientHandshake handshake = handshakeProxy("Bearer instance-secret");

        server.onOpen(socket, handshake);

        assertEquals(1, server.disconnectInstance(instanceId));
        assertEquals(4001, closeArguments.get()[0]);
        assertEquals(0, server.disconnectInstance(UUID.randomUUID()));
        server.onClose(socket, 4001, "Instance token renewed", false);
    }

    @Test
    void broadcastsSingleUserUpdatesToEveryConnectedInstance() throws Exception {
        UUID firstInstance = UUID.randomUUID();
        UUID secondInstance = UUID.randomUUID();
        insertInstance(firstInstance, "survival", "first-token");
        insertInstance(secondInstance, "creative", "second-token");
        List<String> firstMessages = new ArrayList<>();
        List<String> secondMessages = new ArrayList<>();
        WebSocket firstSocket = webSocketProxy(new AtomicReference<>(), firstMessages);
        WebSocket secondSocket = webSocketProxy(new AtomicReference<>(), secondMessages);
        server.onOpen(firstSocket, handshakeProxy("Bearer first-token"));
        server.onOpen(secondSocket, handshakeProxy("Bearer second-token"));

        JsonNode fullSync = new ObjectMapper().readTree(firstMessages.getFirst());
        assertEquals("whitelist_full_sync", fullSync.path("type").asText());
        assertEquals(firstInstance.toString(), fullSync.path("instanceId").asText());
        assertTrue(fullSync.path("payload").path("entries").isArray());

        server.broadcastWhitelistUpdate("whitelist_add",
                new WhitelistEntry("c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8", "Steve", true));
        JsonNode add = new ObjectMapper().readTree(firstMessages.getLast());
        assertEquals("whitelist_add", add.path("type").asText());
        assertFalse(add.has("instanceId"));
        assertEquals("Steve", add.path("payload").path("minecraftName").asText());
        assertFalse(add.path("payload").has("entry"));
        assertTrue(firstMessages.getLast().contains("\"type\":\"whitelist_add\""));
        assertTrue(secondMessages.getLast().contains("\"type\":\"whitelist_add\""));
        assertTrue(firstMessages.getLast().contains("\"active\":true"));
        assertTrue(secondMessages.getLast().contains("\"active\":true"));

        server.broadcastWhitelistUpdate("whitelist_remove",
                new WhitelistEntry("c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8", "Steve", false));

        assertTrue(firstMessages.getLast().contains("\"type\":\"whitelist_remove\""));
        assertTrue(secondMessages.getLast().contains("\"type\":\"whitelist_remove\""));
        assertTrue(firstMessages.getLast().contains("\"minecraftName\":\"Steve\""));
        assertTrue(secondMessages.getLast().contains("\"minecraftName\":\"Steve\""));
        assertTrue(firstMessages.getLast().contains("\"active\":false"));
        assertTrue(secondMessages.getLast().contains("\"active\":false"));
        assertEquals(3, firstMessages.size());
        assertEquals(3, secondMessages.size());
        server.onClose(firstSocket, 1000, "test complete", false);
        server.onClose(secondSocket, 1000, "test complete", false);
    }

    @Test
    void whitelistLinkStateChangesAreIdempotentAndReturnTheProfile() throws SQLException {
        UUID minecraftUuid = UUID.randomUUID();
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO whitelist_links(
                         discord_user_id, minecraft_uuid, minecraft_name, active
                     ) VALUES (?, ?, ?, TRUE)
                     """)) {
            statement.setString(1, "discord-user");
            statement.setObject(2, minecraftUuid);
            statement.setString(3, "Steve");
            statement.executeUpdate();
        }

        ApplicationRepository repository = new ApplicationRepository(database);

        assertTrue(repository.setWhitelistLinkActive("discord-user", false));
        assertEquals(new WhitelistEntry(minecraftUuid.toString(), "Steve", false),
                repository.getWhitelistLink("discord-user").orElseThrow());
        assertFalse(repository.setWhitelistLinkActive("discord-user", false));
        assertTrue(repository.setWhitelistLinkActive("discord-user", true));
    }

    @Test
    void chatMessageKeepsEveryoneAndHereTextWithoutAllowingMentions() {
        String content = "Minecraft says @everyone and @here";

        var message = InstanceWebSocketServer.chatMessageData(content);

        assertEquals(content, message.getContent());
        assertTrue(message.getAllowedMentions().isEmpty());
    }

    private void insertInstance(UUID id, String name, String token) throws SQLException {
        String hash = new InstanceRepository(database).hashToken(token);
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO minecraft_instances(id, name, token_hash) VALUES (?, ?, ?)
                     """)) {
            statement.setObject(1, id);
            statement.setString(2, name);
            statement.setString(3, hash);
            statement.executeUpdate();
        }
    }

    private WebSocket webSocketProxy(AtomicReference<Object[]> closeArguments) {
        return webSocketProxy(closeArguments, new ArrayList<>());
    }

    private WebSocket webSocketProxy(AtomicReference<Object[]> closeArguments, List<String> messages) {
        return (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "close" -> {
                        closeArguments.set(args);
                        yield null;
                    }
                    case "send" -> {
                        messages.add((String) args[0]);
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "test-websocket";
                    default -> null;
                }
        );
    }

    private ClientHandshake handshakeProxy(String authorization) {
        return (ClientHandshake) Proxy.newProxyInstance(
                ClientHandshake.class.getClassLoader(),
                new Class<?>[]{ClientHandshake.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFieldValue" -> "Authorization".equals(args[0]) ? authorization : null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "test-handshake";
                    default -> null;
                }
        );
    }
}
