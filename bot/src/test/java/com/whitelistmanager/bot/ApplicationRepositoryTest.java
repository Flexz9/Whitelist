package com.whitelistmanager.bot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApplicationRepositoryTest {
    private Database database;
    private ApplicationRepository applications;

    @BeforeEach
    void setUp() throws SQLException {
        String databaseName = UUID.randomUUID().toString().replace("-", "");
        database = new Database("jdbc:h2:mem:" + databaseName + ";DB_CLOSE_DELAY=-1", "sa", "");
        applications = new ApplicationRepository(database);
        try (var connection = database.connection();
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE whitelist_links (
                        discord_user_id VARCHAR(64) PRIMARY KEY,
                        minecraft_uuid UUID NOT NULL UNIQUE,
                        minecraft_name VARCHAR(16) NOT NULL,
                        active BOOLEAN NOT NULL DEFAULT TRUE,
                        staff_revoked BOOLEAN NOT NULL DEFAULT FALSE,
                        approved_at TIMESTAMP WITH TIME ZONE,
                        updated_at TIMESTAMP WITH TIME ZONE
                    )
                    """);
            statement.execute("""
                    CREATE TABLE applications (
                        id UUID PRIMARY KEY,
                        discord_user_id VARCHAR(64) NOT NULL,
                        status VARCHAR(16) NOT NULL,
                        minecraft_name VARCHAR(16),
                        minecraft_uuid UUID,
                        expires_at TIMESTAMP,
                        applications_channel_id VARCHAR(64),
                        applications_message_id VARCHAR(64),
                        decided_at TIMESTAMP,
                        decision_reason VARCHAR(256)
                    )
                    """);
        }
    }

    @AfterEach
    void tearDown() {
        database.close();
    }

    @Test
    void departureDoesNotRevokeButStaffRoleRemovalDoesAndRoleAdditionRestores() throws SQLException {
        insertWhitelistLink("member");

        assertTrue(applications.setWhitelistLinkActive("member", false));
        assertTrue(applications.restoreWhitelistLinkOnJoin("member"));

        assertTrue(applications.revokeWhitelistLink("member"));
        assertFalse(applications.restoreWhitelistLinkOnJoin("member"));
        assertFalse(applications.getWhitelistLink("member").orElseThrow().active());
        assertTrue(applications.getWhitelistLinks().getFirst().staffRevoked());

        assertTrue(applications.restoreWhitelistLink("member"));
        assertTrue(applications.getWhitelistLink("member").orElseThrow().active());
        assertFalse(applications.restoreWhitelistLink("member"));
        assertEquals(1, applications.getWhitelistLinks().size());
    }

    @Test
    void startupReconciliationRecognizesRejoinAfterLastLinkUpdate() throws SQLException {
        insertWhitelistLink("member");
        setWhitelistLinkUpdatedAt("member", Instant.parse("2025-01-01T00:00:00Z"));

        assertTrue(applications.restoreWhitelistLinkOnRejoin(
                "member", Instant.parse("2025-01-02T00:00:00Z")));
        assertTrue(applications.getWhitelistLink("member").orElseThrow().active());

        assertTrue(applications.revokeWhitelistLink("member"));
        assertFalse(applications.restoreWhitelistLinkOnRejoin(
                "member", Instant.parse("2025-01-03T00:00:00Z")));
        assertFalse(applications.getWhitelistLink("member").orElseThrow().active());
    }

    @Test
    void normalApprovalClearsStaffRevocationOnExistingLink() throws SQLException {
        insertWhitelistLink("member");
        UUID applicationId = insertApplication("member", "open");
        assertTrue(applications.revokeWhitelistLink("member"));
        assertTrue(applications.isWhitelistLinkStaffRevoked("member"));

        assertTrue(applications.approve(
                applicationId, "member", "Alex", UUID.randomUUID(), "Staff approval"));

        assertFalse(applications.isWhitelistLinkStaffRevoked("member"));
        assertTrue(applications.getWhitelistLink("member").orElseThrow().active());
    }

    @Test
    void leavingClosesOnlyTheMembersOpenApplications() throws SQLException {
        insertApplication("departing-member", "open");
        insertApplication("departing-member", "approved");
        insertApplication("other-member", "open");

        assertEquals(1, applications.closeOpenApplications("departing-member"));

        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     SELECT status, decision_reason
                     FROM applications WHERE discord_user_id = ? ORDER BY status
                     """)) {
            statement.setString(1, "departing-member");
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals("approved", result.getString("status"));
                assertTrue(result.next());
                assertEquals("closed", result.getString("status"));
                assertEquals("Applicant left the Discord server", result.getString("decision_reason"));
                assertFalse(result.next());
            }
        }
    }

    @Test
    void listsOnlyDistinctApplicantsWithOpenApplications() throws SQLException {
        insertApplication("applicant", "open");
        insertApplication("applicant", "open");
        insertApplication("applicant", "rejected");
        insertApplication("other-applicant", "closed");

        assertEquals(java.util.List.of("applicant"), applications.getOpenApplicationDiscordUserIds());
    }

    @Test
    void detectsMinecraftUuidLinkedToAnotherDiscordUser() throws SQLException {
        UUID minecraftUuid = UUID.randomUUID();
        insertWhitelistLink("linked-member", minecraftUuid);

        assertTrue(applications.isMinecraftUuidLinkedToAnotherUser(minecraftUuid, "applicant"));
        assertFalse(applications.isMinecraftUuidLinkedToAnotherUser(minecraftUuid, "linked-member"));
        assertFalse(applications.isMinecraftUuidLinkedToAnotherUser(UUID.randomUUID(), "applicant"));
    }

    @Test
    void detectsAnOpenApplicationForTheSameMinecraftUuid() throws SQLException {
        UUID minecraftUuid = UUID.randomUUID();
        insertApplication("first-applicant", "open", minecraftUuid);

        assertTrue(applications.hasOpenApplicationForMinecraftUuid(minecraftUuid));
        assertFalse(applications.hasOpenApplicationForMinecraftUuid(UUID.randomUUID()));

        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     UPDATE applications SET status = 'rejected' WHERE minecraft_uuid = ?
                     """)) {
            statement.setObject(1, minecraftUuid);
            statement.executeUpdate();
        }
        assertFalse(applications.hasOpenApplicationForMinecraftUuid(minecraftUuid));
    }

    @Test
    void expiresApplicationsAndReturnsTheirDiscordPosts() throws SQLException {
        UUID applicationId = UUID.randomUUID();
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO applications(
                         id, discord_user_id, status, expires_at,
                         applications_channel_id, applications_message_id
                     ) VALUES (?, ?, 'open', ?, ?, ?)
                     """)) {
            statement.setObject(1, applicationId);
            statement.setString(2, "applicant");
            statement.setTimestamp(3, Timestamp.valueOf("2000-01-01 00:00:00"));
            statement.setString(4, "channel");
            statement.setString(5, "message");
            statement.executeUpdate();
        }

        assertEquals(
                new ApplicationRepository.ApplicationPost(applicationId, "channel", "message"),
                applications.expireUndecidedApplications().getFirst()
        );
        assertTrue(applications.expireUndecidedApplications().isEmpty());

        try (var connection = database.connection();
             var statement = connection.prepareStatement("SELECT status FROM applications WHERE id = ?")) {
            statement.setObject(1, applicationId);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals("expired", result.getString("status"));
            }
        }
    }

    @Test
    void doesNotCreateWhitelistLinkWhenApplicationIsAlreadyClosed() throws SQLException {
        UUID applicationId = insertApplication("applicant", "expired");

        assertFalse(applications.approve(applicationId, "applicant", "Steve", UUID.randomUUID(), "late vote"));
        assertTrue(applications.getWhitelistLink("applicant").isEmpty());
    }

    private void insertWhitelistLink(String discordUserId) throws SQLException {
        insertWhitelistLink(discordUserId, UUID.randomUUID());
    }

    private void insertWhitelistLink(String discordUserId, UUID minecraftUuid) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO whitelist_links(discord_user_id, minecraft_uuid, minecraft_name)
                     VALUES (?, ?, ?)
                     """)) {
            statement.setString(1, discordUserId);
            statement.setObject(2, minecraftUuid);
            statement.setString(3, "Steve");
            statement.executeUpdate();
        }
    }

    private void setWhitelistLinkUpdatedAt(String discordUserId, Instant updatedAt) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     UPDATE whitelist_links SET updated_at = ? WHERE discord_user_id = ?
                     """)) {
            statement.setObject(1, updatedAt.atOffset(java.time.ZoneOffset.UTC));
            statement.setString(2, discordUserId);
            statement.executeUpdate();
        }
    }

    private UUID insertApplication(String discordUserId, String status) throws SQLException {
        return insertApplication(discordUserId, status, null);
    }

    private UUID insertApplication(String discordUserId, String status, UUID minecraftUuid) throws SQLException {
        UUID applicationId = UUID.randomUUID();
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO applications(id, discord_user_id, status, minecraft_uuid, expires_at)
                     VALUES (?, ?, ?, ?, TIMESTAMP '2999-01-01 00:00:00')
                     """)) {
            statement.setObject(1, applicationId);
            statement.setString(2, discordUserId);
            statement.setString(3, status);
            statement.setObject(4, minecraftUuid);
            statement.executeUpdate();
        }
        return applicationId;
    }
}
