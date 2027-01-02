package com.whitelistmanager.bot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceRepositoryTest {
    private Database database;
    private InstanceRepository instances;

    @BeforeEach
    void setUp() throws SQLException {
        database = new Database(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "sa",
                ""
        );
        instances = new InstanceRepository(database);
        try (var connection = database.connection();
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE minecraft_instances (
                        id UUID PRIMARY KEY,
                        name VARCHAR(128) NOT NULL UNIQUE,
                        token_hash VARCHAR(128) NOT NULL,
                        connected_channel_id VARCHAR(128)
                    )
                    """);
        }
    }

    @AfterEach
    void tearDown() {
        database.close();
    }

    @Test
    void renewTokenStoresOnlyItsHashAndReturnsTheNewRawToken() throws SQLException {
        UUID instanceId = UUID.randomUUID();
        String oldHash = instances.hashToken("previous-token");
        insertInstance(instanceId, "survival", oldHash);

        InstanceRepository.CreatedInstance renewed = instances.renewToken("survival").orElseThrow();

        assertEquals(instanceId, renewed.id());
        assertTrue(renewed.token().matches("[A-Za-z0-9_-]{43}"));
        assertNotEquals("previous-token", renewed.token());
        String storedHash = readStoredHash("survival");
        assertEquals(instances.hashToken(renewed.token()), storedHash);
        assertNotEquals(oldHash, storedHash);
        assertFalse(storedHash.equals(renewed.token()));
    }

    @Test
    void renewTokenReturnsEmptyForUnknownInstance() throws SQLException {
        assertTrue(instances.renewToken("missing").isEmpty());
    }

    @Test
    void getConnectedChannelIdsReturnsOnlyConfiguredChannels() throws SQLException {
        insertInstance(UUID.randomUUID(), "survival", instances.hashToken("token"));
        insertInstance(UUID.randomUUID(), "without-channel", instances.hashToken("token"));
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     UPDATE minecraft_instances SET connected_channel_id = ? WHERE name = ?
                     """)) {
            statement.setString(1, "connected-channel");
            statement.setString(2, "survival");
            statement.executeUpdate();
        }

        assertEquals(List.of("connected-channel"), instances.getConnectedChannelIds());
    }

    private void insertInstance(UUID id, String name, String tokenHash) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO minecraft_instances(id, name, token_hash) VALUES (?, ?, ?)
                     """)) {
            statement.setObject(1, id);
            statement.setString(2, name);
            statement.setString(3, tokenHash);
            statement.executeUpdate();
        }
    }

    private String readStoredHash(String name) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement(
                     "SELECT token_hash FROM minecraft_instances WHERE name = ?")) {
            statement.setString(1, name);
            try (var result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("Test instance was not found");
                }
                return result.getString("token_hash");
            }
        }
    }
}
