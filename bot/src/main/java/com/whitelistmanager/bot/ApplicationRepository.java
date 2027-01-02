package com.whitelistmanager.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.whitelistmanager.shared.WhitelistEntry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class ApplicationRepository {
    private final Database database;

    public ApplicationRepository(Database database) {
        this.database = database;
    }

    public boolean hasOpenApplication(String discordUserId) throws SQLException {
        return database.query(
                "SELECT 1 FROM applications WHERE discord_user_id = ? AND status = 'open'",
                statement -> statement.setString(1, discordUserId),
                ResultSet::next
        );
    }

    public boolean hasOpenApplicationForMinecraftUuid(UUID minecraftUuid) throws SQLException {
        return database.query("""
                     SELECT 1 FROM applications
                     WHERE minecraft_uuid = ? AND status = 'open'
                     """, statement -> statement.setObject(1, minecraftUuid), ResultSet::next);
    }

    public boolean isMinecraftUuidLinkedToAnotherUser(UUID minecraftUuid, String discordUserId)
            throws SQLException {
        return database.query("""
                     SELECT 1 FROM whitelist_links
                     WHERE minecraft_uuid = ? AND discord_user_id <> ?
                     """, statement -> {
            statement.setObject(1, minecraftUuid);
            statement.setString(2, discordUserId);
        }, ResultSet::next);
    }

    public UUID submit(String discordUserId, String minecraftName, UUID minecraftUuid,
                       String answersJson, boolean deprecatedMigration) throws SQLException {
        UUID applicationId = UUID.randomUUID();
        database.update("""
                     INSERT INTO applications(
                         id, discord_user_id, minecraft_name, minecraft_uuid, answers,
                         status, deprecated_migration, expires_at
                     ) VALUES (?, ?, ?, ?, ?::jsonb, 'open', ?, NOW() + INTERVAL '14 days')
                     """, statement -> {
            statement.setObject(1, applicationId);
            statement.setString(2, discordUserId);
            statement.setString(3, minecraftName);
            statement.setObject(4, minecraftUuid);
            statement.setString(5, answersJson);
            statement.setBoolean(6, deprecatedMigration);
        });
        return applicationId;
    }

    public boolean approve(UUID applicationId, String discordUserId, String minecraftName,
                           UUID minecraftUuid, String decisionReason) throws SQLException {
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement application = connection.prepareStatement("""
                    UPDATE applications
                    SET status = 'approved', decided_at = NOW(), decision_reason = ?
                    WHERE id = ? AND status = 'open'
                    """)) {
                application.setString(1, decisionReason);
                application.setObject(2, applicationId);
                if (application.executeUpdate() == 0) {
                    connection.rollback();
                    return false;
                }

                int updated;
                try (PreparedStatement link = connection.prepareStatement("""
                        UPDATE whitelist_links
                        SET minecraft_uuid = ?, minecraft_name = ?, active = TRUE,
                            approved_at = NOW(), updated_at = NOW(), staff_revoked = FALSE
                        WHERE discord_user_id = ?
                        """)) {
                    link.setObject(1, minecraftUuid);
                    link.setString(2, minecraftName);
                    link.setString(3, discordUserId);
                    updated = link.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement link = connection.prepareStatement("""
                            INSERT INTO whitelist_links(
                                discord_user_id, minecraft_uuid, minecraft_name,
                                active, approved_at, updated_at
                            ) VALUES (?, ?, ?, TRUE, NOW(), NOW())
                            """)) {
                        link.setString(1, discordUserId);
                        link.setObject(2, minecraftUuid);
                        link.setString(3, minecraftName);
                        link.executeUpdate();
                    }
                }
                connection.commit();
                return true;
            } catch (SQLException error) {
                connection.rollback();
                throw error;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    public boolean reject(UUID applicationId, String decisionReason) throws SQLException {
        return database.update("""
                     UPDATE applications
                     SET status = 'rejected', decided_at = NOW(), decision_reason = ?
                     WHERE id = ? AND status = 'open'
                     """, statement -> {
            statement.setString(1, decisionReason);
            statement.setObject(2, applicationId);
        }) > 0;
    }

    public boolean setWhitelistLinkActive(String discordUserId, boolean active) throws SQLException {
        return database.update("""
                     UPDATE whitelist_links
                     SET active = ?, updated_at = NOW()
                     WHERE discord_user_id = ? AND active <> ?
                     """, statement -> {
            statement.setBoolean(1, active);
            statement.setString(2, discordUserId);
            statement.setBoolean(3, active);
        }) > 0;
    }

    public boolean revokeWhitelistLink(String discordUserId) throws SQLException {
        return database.update("""
                     UPDATE whitelist_links
                     SET active = FALSE, staff_revoked = TRUE, updated_at = NOW()
                     WHERE discord_user_id = ? AND (active <> FALSE OR staff_revoked <> TRUE)
                     """, statement -> statement.setString(1, discordUserId)) > 0;
    }

    public boolean restoreWhitelistLink(String discordUserId) throws SQLException {
        return database.update("""
                     UPDATE whitelist_links
                     SET active = TRUE, staff_revoked = FALSE, updated_at = NOW()
                     WHERE discord_user_id = ? AND (active <> TRUE OR staff_revoked <> FALSE)
                     """, statement -> statement.setString(1, discordUserId)) > 0;
    }

    public boolean restoreWhitelistLinkOnJoin(String discordUserId) throws SQLException {
        return database.update("""
                     UPDATE whitelist_links
                     SET active = TRUE, updated_at = NOW()
                     WHERE discord_user_id = ? AND staff_revoked = FALSE AND active <> TRUE
                     """, statement -> statement.setString(1, discordUserId)) > 0;
    }

    public boolean restoreWhitelistLinkOnRejoin(String discordUserId, Instant memberJoinedAt)
            throws SQLException {
        return database.update("""
                     UPDATE whitelist_links
                     SET active = TRUE, updated_at = NOW()
                     WHERE discord_user_id = ? AND staff_revoked = FALSE
                       AND updated_at < ?
                     """, statement -> {
            statement.setString(1, discordUserId);
            statement.setObject(2, OffsetDateTime.ofInstant(memberJoinedAt, ZoneOffset.UTC));
        }) > 0;
    }

    public boolean isWhitelistLinkStaffRevoked(String discordUserId) throws SQLException {
        return database.query("""
                     SELECT staff_revoked FROM whitelist_links WHERE discord_user_id = ?
                     """, statement -> statement.setString(1, discordUserId),
                result -> result.next() && result.getBoolean("staff_revoked"));
    }

    public List<WhitelistLink> getWhitelistLinks() throws SQLException {
        return database.query("""
                     SELECT discord_user_id, minecraft_uuid, minecraft_name, active, staff_revoked
                     FROM whitelist_links
                     """, result -> {
            List<WhitelistLink> links = new ArrayList<>();
            while (result.next()) {
                links.add(new WhitelistLink(
                        result.getString("discord_user_id"),
                        new WhitelistEntry(
                                result.getString("minecraft_uuid"),
                                result.getString("minecraft_name"),
                                result.getBoolean("active")
                        ),
                        result.getBoolean("staff_revoked")
                ));
            }
            return links;
        });
    }

    public List<WhitelistEntry> getActiveWhitelistEntries() throws SQLException {
        return database.query(
                "SELECT minecraft_uuid, minecraft_name FROM whitelist_links WHERE active = TRUE",
                result -> {
                    List<WhitelistEntry> entries = new ArrayList<>();
                    while (result.next()) {
                        entries.add(new WhitelistEntry(
                                result.getString("minecraft_uuid"),
                                result.getString("minecraft_name"),
                                true
                        ));
                    }
                    return entries;
                });
    }

    public Optional<WhitelistEntry> getWhitelistLink(String discordUserId) throws SQLException {
        return database.query("""
                     SELECT minecraft_uuid, minecraft_name, active
                     FROM whitelist_links
                     WHERE discord_user_id = ?
                     """, statement -> statement.setString(1, discordUserId), result -> {
            if (!result.next()) {
                return Optional.empty();
            }
            return Optional.of(new WhitelistEntry(
                    result.getString("minecraft_uuid"),
                    result.getString("minecraft_name"),
                    result.getBoolean("active")
            ));
        });
    }

    public int closeOpenApplications(String discordUserId) throws SQLException {
        return database.update("""
                     UPDATE applications
                     SET status = 'closed', decided_at = NOW(),
                         decision_reason = 'Applicant left the Discord server'
                     WHERE discord_user_id = ? AND status = 'open'
                     """, statement -> statement.setString(1, discordUserId));
    }

    public List<String> getOpenApplicationDiscordUserIds() throws SQLException {
        return database.query("""
                     SELECT DISTINCT discord_user_id
                     FROM applications
                     WHERE status = 'open'
                     """, result -> {
            List<String> discordUserIds = new ArrayList<>();
            while (result.next()) {
                discordUserIds.add(result.getString("discord_user_id"));
            }
            return discordUserIds;
        });
    }

    public List<ApplicationPost> expireUndecidedApplications() throws SQLException {
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT id, applications_channel_id, applications_message_id
                    FROM applications
                    WHERE status = 'open' AND expires_at <= NOW()
                    FOR UPDATE
                    """);
                 ResultSet result = select.executeQuery();
                 PreparedStatement expire = connection.prepareStatement("""
                    UPDATE applications
                    SET status = 'expired', decided_at = NOW(),
                        decision_reason = 'No decision within 14 days'
                    WHERE id = ? AND status = 'open'
                    """)) {
                List<ApplicationPost> expiredPosts = new ArrayList<>();
                while (result.next()) {
                    UUID applicationId = UUID.fromString(result.getString("id"));
                    expire.setObject(1, applicationId);
                    if (expire.executeUpdate() > 0) {
                        String channelId = result.getString("applications_channel_id");
                        String messageId = result.getString("applications_message_id");
                        if (channelId != null && messageId != null) {
                            expiredPosts.add(new ApplicationPost(applicationId, channelId, messageId));
                        }
                    }
                }
                connection.commit();
                return expiredPosts;
            } catch (SQLException error) {
                connection.rollback();
                throw error;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    public void setApplicationPostMessage(UUID applicationId, String channelId, String messageId)
            throws SQLException {
        database.update("""
                     UPDATE applications
                     SET applications_channel_id = ?, applications_message_id = ?
                     WHERE id = ?
                     """, statement -> {
            statement.setString(1, channelId);
            statement.setString(2, messageId);
            statement.setObject(3, applicationId);
        });
    }

    public void setVote(UUID applicationId, String staffUserId, boolean approved) throws SQLException {
        database.update("""
                     UPDATE applications
                     SET staff_votes = staff_votes || jsonb_build_object(CAST(? AS text), CAST(? AS text))
                     WHERE id = ? AND status = 'open'
                     """, statement -> {
            statement.setString(1, staffUserId);
            statement.setString(2, approved ? "approve" : "reject");
            statement.setObject(3, applicationId);
        });
    }

    public VoteSummary getVoteSummary(UUID applicationId) throws SQLException {
        return database.query("""
                     SELECT discord_user_id, minecraft_name, minecraft_uuid, staff_votes
                     FROM applications WHERE id = ? AND status = 'open'
                     """, statement -> statement.setObject(1, applicationId), result -> {
            if (!result.next()) {
                return null;
            }
            Map<String, String> votes = new HashMap<>();
            ObjectMapper mapper = new ObjectMapper();
            try {
                var node = mapper.readTree(result.getString("staff_votes"));
                node.fields().forEachRemaining(field ->
                        votes.put(field.getKey(), field.getValue().asText()));
            } catch (Exception error) {
                throw new SQLException("Could not parse staff votes", error);
            }
            return new VoteSummary(
                    result.getString("discord_user_id"),
                    result.getString("minecraft_name"),
                    UUID.fromString(result.getString("minecraft_uuid")),
                    votes
            );
        });
    }

    public record VoteSummary(String discordUserId, String minecraftName, UUID minecraftUuid,
                              Map<String, String> votes) {
    }

    public record ApplicationPost(UUID applicationId, String channelId, String messageId) {
    }

    public record WhitelistLink(String discordUserId, WhitelistEntry entry, boolean staffRevoked) {
    }
}
