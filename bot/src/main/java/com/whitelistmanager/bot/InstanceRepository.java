package com.whitelistmanager.bot;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class InstanceRepository {
    private final Database database;
    private final SecureRandom random = new SecureRandom();

    public InstanceRepository(Database database) {
        this.database = database;
    }

    public CreatedInstance create(String name, String ip, int port, String modpack) throws SQLException {
        UUID id = UUID.randomUUID();
        String token = generateToken();

        database.update("""
                     INSERT INTO minecraft_instances(id, name, ip, port, modpack, token_hash)
                     VALUES (?, ?, ?, ?, ?, ?)
                     """, statement -> {
            statement.setObject(1, id);
            statement.setString(2, name);
            statement.setString(3, ip);
            statement.setInt(4, port);
            statement.setString(5, modpack);
            statement.setString(6, hashToken(token));
        });
        return new CreatedInstance(id, token);
    }

    public Optional<CreatedInstance> renewToken(String name) throws SQLException {
        String token = generateToken();
        try (Connection connection = database.connection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE minecraft_instances SET token_hash = ? WHERE name = ?
                    """)) {
                update.setString(1, hashToken(token));
                update.setString(2, name);
                if (update.executeUpdate() == 0) {
                    connection.rollback();
                    return Optional.empty();
                }

                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id FROM minecraft_instances WHERE name = ?")) {
                    select.setString(1, name);
                    try (var result = select.executeQuery()) {
                        if (!result.next()) {
                            throw new SQLException("Instance disappeared during token renewal");
                        }
                        UUID id = result.getObject("id", UUID.class);
                        connection.commit();
                        return Optional.of(new CreatedInstance(id, token));
                    }
                }
            } catch (SQLException error) {
                connection.rollback();
                throw error;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        }
    }

    public void updateDiscordChannels(UUID id, String categoryId, String generalId, String infoId,
                                      String connectedId) throws SQLException {
        database.update("""
                     UPDATE minecraft_instances
                     SET category_id = ?, general_channel_id = ?, info_channel_id = ?, connected_channel_id = ?
                     WHERE id = ?
                     """, statement -> {
            statement.setString(1, categoryId);
            statement.setString(2, generalId);
            statement.setString(3, infoId);
            statement.setString(4, connectedId);
            statement.setObject(5, id);
        });
    }

    public List<String> getConnectedChannelIds() throws SQLException {
        return database.query("""
                     SELECT connected_channel_id
                     FROM minecraft_instances
                     WHERE connected_channel_id IS NOT NULL
                     """, result -> {
            List<String> channelIds = new ArrayList<>();
            while (result.next()) {
                channelIds.add(result.getString("connected_channel_id"));
            }
            return channelIds;
        });
    }

    public UUID authenticateToken(String token) throws SQLException {
        String hash = hashToken(token);
        return database.query(
                "SELECT id FROM minecraft_instances WHERE token_hash = ?",
                statement -> statement.setString(1, hash),
                result -> result.next() ? result.getObject("id", UUID.class) : null
        );
    }

    public void setOnline(UUID instanceId, boolean online) throws SQLException {
        database.update("""
                     UPDATE minecraft_instances
                     SET online = ?, last_seen_at = NOW()
                     WHERE id = ?
                     """, statement -> {
            statement.setBoolean(1, online);
            statement.setObject(2, instanceId);
        });
    }

    public String getGeneralChannelId(UUID instanceId) throws SQLException {
        return database.query(
                "SELECT general_channel_id FROM minecraft_instances WHERE id = ?",
                statement -> statement.setObject(1, instanceId),
                result -> result.next() ? result.getString("general_channel_id") : null
        );
    }

    public void insertInteractionLogs(UUID instanceId, JsonNode logs) throws SQLException {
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

    public String generateToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    public record CreatedInstance(UUID id, String token) {
    }
}
