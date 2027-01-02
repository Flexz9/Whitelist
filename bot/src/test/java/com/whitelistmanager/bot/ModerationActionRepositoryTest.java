package com.whitelistmanager.bot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModerationActionRepositoryTest {
    private Database database;
    private ModerationActionRepository moderationActions;

    @BeforeEach
    void setUp() throws SQLException {
        database = new Database(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "sa",
                ""
        );
        moderationActions = new ModerationActionRepository(database);
        try (var connection = database.connection();
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE moderation_actions (
                        id UUID PRIMARY KEY,
                        discord_user_id TEXT NOT NULL,
                        guild_id TEXT NOT NULL,
                        channel_id TEXT NOT NULL,
                        action TEXT NOT NULL,
                        success BOOLEAN NOT NULL,
                        detail TEXT,
                        occurred_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
        }
    }

    @AfterEach
    void tearDown() {
        database.close();
    }

    @Test
    void recordsSuccessfulEntryBan() throws SQLException {
        moderationActions.recordSuccessfulEntryBan("user-1", "guild-1", "channel-1");

        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     SELECT discord_user_id, guild_id, channel_id, action, success, detail
                     FROM moderation_actions
                     """);
             var result = statement.executeQuery()) {
            result.next();
            assertEquals("user-1", result.getString("discord_user_id"));
            assertEquals("guild-1", result.getString("guild_id"));
            assertEquals("channel-1", result.getString("channel_id"));
            assertEquals("BAN", result.getString("action"));
            assertEquals(true, result.getBoolean("success"));
            assertEquals("Posted a message in the protected entry channel", result.getString("detail"));
        }
    }
}
