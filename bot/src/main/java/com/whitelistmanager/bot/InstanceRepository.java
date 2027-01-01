package com.whitelistmanager.bot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Base64;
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

        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO minecraft_instances(id, name, ip, port, modpack, token_hash)
                     VALUES (?, ?, ?, ?, ?, ?)
                     """)) {
            statement.setObject(1, id);
            statement.setString(2, name);
            statement.setString(3, ip);
            statement.setInt(4, port);
            statement.setString(5, modpack);
            statement.setString(6, hashToken(token));
            statement.executeUpdate();
        }
        return new CreatedInstance(id, token);
    }

    public void updateDiscordChannels(UUID id, String categoryId, String generalId, String infoId,
                                      String connectedId) throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     UPDATE minecraft_instances
                     SET category_id = ?, general_channel_id = ?, info_channel_id = ?, connected_channel_id = ?
                     WHERE id = ?
                     """)) {
            statement.setString(1, categoryId);
            statement.setString(2, generalId);
            statement.setString(3, infoId);
            statement.setString(4, connectedId);
            statement.setObject(5, id);
            statement.executeUpdate();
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
