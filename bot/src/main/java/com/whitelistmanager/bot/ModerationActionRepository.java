package com.whitelistmanager.bot;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

public final class ModerationActionRepository {
    private final Database database;

    public ModerationActionRepository(Database database) {
        this.database = database;
    }

    public void recordSuccessfulEntryBan(String discordUserId, String guildId, String channelId)
            throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO moderation_actions(
                         id, discord_user_id, guild_id, channel_id, action, success, detail
                     ) VALUES (?, ?, ?, ?, 'BAN', TRUE, 'Posted a message in the protected entry channel')
                     """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, discordUserId);
            statement.setString(3, guildId);
            statement.setString(4, channelId);
            statement.executeUpdate();
        }
    }
}
