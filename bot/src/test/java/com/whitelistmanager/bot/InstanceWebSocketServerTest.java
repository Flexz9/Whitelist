package com.whitelistmanager.bot;

import net.dv8tion.jda.api.JDA;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
                        minecraft_uuid UUID NOT NULL,
                        minecraft_name VARCHAR(16) NOT NULL,
                        active BOOLEAN NOT NULL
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
        return (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "close" -> {
                        closeArguments.set(args);
                        yield null;
                    }
                    case "send" -> null;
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
