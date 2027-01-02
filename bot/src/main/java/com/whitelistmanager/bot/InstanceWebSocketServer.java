package com.whitelistmanager.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.whitelistmanager.shared.WhitelistEntry;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class InstanceWebSocketServer extends WebSocketServer {
    private static final Logger LOG = LoggerFactory.getLogger(InstanceWebSocketServer.class);

    private final BotConfig config;
    private final Database database;
    private final JDA jda;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<WebSocket, UUID> connections = new ConcurrentHashMap<>();
    private final InstanceRepository instances;

    public InstanceWebSocketServer(BotConfig config, Database database, JDA jda) {
        super(new InetSocketAddress(config.websocketPort()));
        this.config = config;
        this.database = database;
        this.jda = jda;
        this.instances = new InstanceRepository(database);
        setConnectionLostTimeout(30);
    }

    @Override
    public void onOpen(WebSocket connection, ClientHandshake handshake) {
        String authorization = handshake.getFieldValue("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            connection.close(4401, "Missing instance token");
            return;
        }
        String token = authorization.substring("Bearer ".length()).trim();
        UUID instanceId = authenticate(token);
        if (instanceId == null) {
            connection.close(4401, "Invalid instance token");
            return;
        }
        connections.put(connection, instanceId);
        markOnline(instanceId, true);
        sendFullWhitelist(connection, instanceId);
    }

    private UUID authenticate(String token) {
        String hash = instances.hashToken(token);
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT id FROM minecraft_instances WHERE token_hash = ?")) {
            statement.setString(1, hash);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getObject("id", UUID.class) : null;
            }
        } catch (SQLException error) {
            throw new IllegalStateException("Could not authenticate instance", error);
        }
    }

    private void markOnline(UUID instanceId, boolean online) {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     UPDATE minecraft_instances
                     SET online = ?, last_seen_at = NOW()
                     WHERE id = ?
                     """)) {
            statement.setBoolean(1, online);
            statement.setObject(2, instanceId);
            statement.executeUpdate();
        } catch (SQLException error) {
            throw new IllegalStateException("Could not update instance state", error);
        }
    }

    private void sendFullWhitelist(WebSocket connection, UUID instanceId) {
        try (Connection db = database.connection();
             PreparedStatement statement = db.prepareStatement(
                     "SELECT minecraft_uuid, minecraft_name FROM whitelist_links WHERE active = TRUE")) {
            try (ResultSet result = statement.executeQuery()) {
                var entries = new java.util.ArrayList<Map<String, Object>>();
                while (result.next()) {
                    entries.add(Map.of(
                            "minecraftUuid", result.getString("minecraft_uuid"),
                            "minecraftName", result.getString("minecraft_name"),
                            "active", true
                    ));
                }
                connection.send(mapper.writeValueAsString(Map.of(
                        "type", "whitelist_full_sync",
                        "instanceId", instanceId.toString(),
                        "payload", Map.of("entries", entries)
                )));
            }
        } catch (Exception error) {
            throw new IllegalStateException("Could not send whitelist sync", error);
        }
    }

    @Override
    public void onClose(WebSocket connection, int code, String reason, boolean remote) {
        UUID instanceId = connections.remove(connection);
        if (instanceId != null) {
            markOnline(instanceId, false);
        }
    }

    @Override
    public void onMessage(WebSocket connection, String message) {
        UUID instanceId = connections.get(connection);
        if (instanceId == null) {
            connection.close(4401, "Not authenticated");
            return;
        }
        try {
            JsonNode root = mapper.readTree(message);
            String type = root.path("type").asText();
            if ("chat".equals(type)) {
                relayChat(instanceId, root.path("payload").path("content").asText());
            } else if ("interaction_log_batch".equals(type)) {
                insertInteractionLogs(instanceId, root.path("payload").path("logs"));
            }
        } catch (Exception error) {
            connection.send("{\"type\":\"error\",\"payload\":{\"message\":\"Invalid message\"}}");
        }
    }

    @Override
    public void onMessage(WebSocket connection, ByteBuffer message) {
        onMessage(connection, new String(message.array(), java.nio.charset.StandardCharsets.UTF_8));
    }

    private void relayChat(UUID instanceId, String content) {
        try (Connection db = database.connection();
             PreparedStatement statement = db.prepareStatement(
                     "SELECT general_channel_id FROM minecraft_instances WHERE id = ?")) {
            statement.setObject(1, instanceId);
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    String channelId = result.getString("general_channel_id");
                    if (channelId != null) {
                        jda.getTextChannelById(channelId).sendMessage(chatMessageData(content)).queue();
                    }
                }
            }
        } catch (SQLException error) {
            throw new IllegalStateException("Could not relay chat", error);
        }
    }

    static MessageCreateData chatMessageData(String content) {
        return new MessageCreateBuilder()
                .setContent(content)
                .setAllowedMentions(List.of())
                .build();
    }

    private void insertInteractionLogs(UUID instanceId, JsonNode logs) throws SQLException {
        if (!logs.isArray()) {
            return;
        }
        try (Connection db = database.connection();
             PreparedStatement statement = db.prepareStatement("""
                     INSERT INTO interaction_logs(
                         instance_id, minecraft_uuid, minecraft_name, action, dimension,
                         x, y, z, target, occurred_at
                     ) VALUES (?, ?::uuid, ?, ?, ?, ?, ?, ?, ?, ?)
                     """)) {
            for (JsonNode log : logs) {
                String uuid = log.path("minecraftUuid").asText(null);
                statement.setObject(1, instanceId);
                if (uuid == null || uuid.isBlank()) {
                    statement.setObject(2, null);
                } else {
                    statement.setObject(2, UUID.fromString(uuid));
                }
                statement.setString(3, log.path("minecraftName").asText(null));
                statement.setString(4, log.path("action").asText());
                statement.setString(5, log.path("dimension").asText(null));
                statement.setDouble(6, log.path("x").asDouble());
                statement.setDouble(7, log.path("y").asDouble());
                statement.setDouble(8, log.path("z").asDouble());
                statement.setString(9, log.path("target").asText(null));
                statement.setTimestamp(10, Timestamp.from(
                        Instant.ofEpochMilli(log.path("occurredAtEpochMillis").asLong())));
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    public void broadcast(String message) {
        for (WebSocket connection : connections.keySet()) {
            try {
                connection.send(message);
            } catch (RuntimeException error) {
                LOG.error("Could not broadcast a message to an instance", error);
            }
        }
    }

    public void broadcastWhitelistUpdate(String type, WhitelistEntry entry) {
        if (!"whitelist_add".equals(type) && !"whitelist_remove".equals(type)) {
            throw new IllegalArgumentException("Unsupported whitelist update type: " + type);
        }
        if (entry == null) {
            throw new IllegalArgumentException("Whitelist update entry must not be null");
        }
        try {
            broadcast(mapper.writeValueAsString(Map.of(
                    "type", type,
                    "payload", entry
            )));
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Could not broadcast whitelist update", error);
        }
    }

    public int disconnectInstance(UUID instanceId) {
        int disconnected = 0;
        for (Map.Entry<WebSocket, UUID> entry : connections.entrySet()) {
            if (!instanceId.equals(entry.getValue())) {
                continue;
            }
            try {
                entry.getKey().close(4001, "Instance token renewed");
                disconnected++;
            } catch (RuntimeException error) {
                LOG.error("Could not disconnect renewed instance {}", instanceId, error);
            }
        }
        return disconnected;
    }

    @Override
    public void onError(WebSocket connection, Exception error) {
        LOG.error("WebSocket error for connection {}", connection, error);
    }

    @Override
    public void onStart() {
    }
}
