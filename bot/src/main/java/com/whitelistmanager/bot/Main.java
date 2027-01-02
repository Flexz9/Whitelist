package com.whitelistmanager.bot;

import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class Main {
    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--migrate-only".equals(args[0])) {
            String url = System.getenv("DATABASE_URL");
            String user = System.getenv("DATABASE_USER");
            String password = System.getenv("DATABASE_PASSWORD");
            if (url == null || user == null || password == null) {
                throw new IllegalStateException("DATABASE_URL, DATABASE_USER, and DATABASE_PASSWORD are required");
            }
            try (Database database = new Database(url, user, password)) {
                database.migrate();
            }
            return;
        }
        BotConfig config = BotConfig.load();
        Database database = new Database(config.databaseUrl(), config.databaseUser(), config.databasePassword());
        database.migrate();

        WhitelistUpdateBroadcaster broadcasts = new WhitelistUpdateBroadcaster();
        EntryChannelListener entryChannelListener = new EntryChannelListener(config, database);
        ApplicationVotingListener applicationVotingListener =
                new ApplicationVotingListener(config, database, broadcasts);
        InstanceCommandListener instanceCommandListener = new InstanceCommandListener(config, database);
        MembershipListener membershipListener = new MembershipListener(config, database, broadcasts);
        DiscordBot discordBot = new DiscordBot(entryChannelListener, membershipListener);
        JDA jda = JDABuilder.createLight(config.discordToken(),
                        GatewayIntent.GUILD_MEMBERS,
                        GatewayIntent.GUILD_MESSAGES,
                        GatewayIntent.GUILD_MESSAGE_REACTIONS)
                .setMemberCachePolicy(MemberCachePolicy.ALL)
                .setChunkingFilter(ChunkingFilter.ALL)
                .addEventListeners(discordBot, entryChannelListener, applicationVotingListener,
                        instanceCommandListener, membershipListener)
                .build();
        jda.awaitReady();

        ScheduledExecutorService expiryScheduler = Executors.newSingleThreadScheduledExecutor();
        expiryScheduler.scheduleWithFixedDelay(() -> {
            try {
                applicationVotingListener.expireUndecidedApplications(jda);
            } catch (SQLException error) {
                LOG.error("Could not expire undecided applications", error);
            }
        }, 0, 1, TimeUnit.HOURS);

        InstanceWebSocketServer webSocketServer = new InstanceWebSocketServer(config, database, jda);
        instanceCommandListener.setWebSocketServer(webSocketServer);
        broadcasts.setWebSocketServer(webSocketServer);
        webSocketServer.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            expiryScheduler.shutdownNow();
            database.close();
        }));
    }

    private Main() {
    }
}
