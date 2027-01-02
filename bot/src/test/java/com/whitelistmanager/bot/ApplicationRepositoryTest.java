package com.whitelistmanager.bot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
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
                        updated_at TIMESTAMP
                    )
                    """);
            statement.execute("""
                    CREATE TABLE applications (
                        discord_user_id VARCHAR(64) NOT NULL,
                        status VARCHAR(16) NOT NULL,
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

    private void insertWhitelistLink(String discordUserId) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO whitelist_links(discord_user_id, minecraft_uuid, minecraft_name)
                     VALUES (?, ?, ?)
                     """)) {
            statement.setString(1, discordUserId);
            statement.setObject(2, UUID.randomUUID());
            statement.setString(3, "Steve");
            statement.executeUpdate();
        }
    }

    private void insertApplication(String discordUserId, String status) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO applications(discord_user_id, status) VALUES (?, ?)
                     """)) {
            statement.setString(1, discordUserId);
            statement.setString(2, status);
            statement.executeUpdate();
        }
    }
}
