package com.whitelistmanager.bot;

import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MembershipListenerTest {
    private Database database;
    private MembershipListener membership;

    @BeforeEach
    void setUp() throws SQLException {
        String databaseName = UUID.randomUUID().toString().replace("-", "");
        database = new Database("jdbc:h2:mem:" + databaseName + ";DB_CLOSE_DELAY=-1", "sa", "");
        BotConfig config = new BotConfig(
                "token", "guild", null, null, null, null, null, null, null, null,
                "jdbc:h2:mem:" + databaseName, "sa", "", 0, "welcome", "rules");
        membership = new MembershipListener(config, database, new WhitelistUpdateBroadcaster());
        try (var connection = database.connection();
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE applications (
                        id UUID PRIMARY KEY,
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
    void startupClosesOpenApplicationsForUsersNotInGuild() throws SQLException {
        insertApplication("departed-member", "open");
        insertApplication("present-member", "open");
        insertApplication("departed-member", "approved");

        membership.reconcileOpenApplications(guildWithPresentMember("present-member"));

        assertEquals("closed", applicationStatus("departed-member", "closed"));
        assertEquals("Applicant left the Discord server",
                applicationDecisionReason("departed-member", "closed"));
        assertEquals("open", applicationStatus("present-member", "open"));
        assertEquals("approved", applicationStatus("departed-member", "approved"));
    }

    private Guild guildWithPresentMember(String presentMemberId) {
        Member member = (Member) Proxy.newProxyInstance(
                Member.class.getClassLoader(), new Class<?>[]{Member.class}, (proxy, method, args) -> null);
        return (Guild) Proxy.newProxyInstance(
                Guild.class.getClassLoader(),
                new Class<?>[]{Guild.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getMemberById")) {
                        return presentMemberId.equals(args[0]) ? member : null;
                    }
                    return null;
                });
    }

    private void insertApplication(String discordUserId, String status) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     INSERT INTO applications(id, discord_user_id, status)
                     VALUES (?, ?, ?)
                     """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, discordUserId);
            statement.setString(3, status);
            statement.executeUpdate();
        }
    }

    private String applicationStatus(String discordUserId, String currentStatus) throws SQLException {
        return queryApplication(discordUserId, currentStatus, "status");
    }

    private String applicationDecisionReason(String discordUserId, String currentStatus) throws SQLException {
        return queryApplication(discordUserId, currentStatus, "decision_reason");
    }

    private String queryApplication(String discordUserId, String status, String column) throws SQLException {
        try (var connection = database.connection();
             var statement = connection.prepareStatement("""
                     SELECT %s FROM applications WHERE discord_user_id = ? AND status = ?
                     """.formatted(column))) {
            statement.setString(1, discordUserId);
            statement.setString(2, status);
            try (var result = statement.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return result.getString(1);
            }
        }
    }
}
