package com.whitelistmanager.bot;

import java.util.Map;

public record BotConfig(
        String discordToken,
        String discordGuildId,
        String entryChannelId,
        String applicationsChannelId,
        String supportChannelId,
        String whitelistRoleId,
        String adminRoleId,
        String moderatorRoleId,
        String connectedChatRoleId,
        String deprecatedWhitelistRoleId,
        String databaseUrl,
        String databaseUser,
        String databasePassword,
        int websocketPort,
        String welcomeMessage,
        String rulesMessage
) {
    public static BotConfig load() {
        Map<String, String> env = System.getenv();
        require(env, "DISCORD_TOKEN");
        require(env, "DATABASE_URL");
        require(env, "DATABASE_USER");
        require(env, "DATABASE_PASSWORD");

        return new BotConfig(
                env.get("DISCORD_TOKEN"),
                env.get("DISCORD_GUILD_ID"),
                env.get("APPLICATION_ENTRY_CHANNEL_ID"),
                env.get("APPLICATIONS_CHANNEL_ID"),
                env.get("SUPPORT_CHANNEL_ID"),
                env.get("WHITELIST_ROLE_ID"),
                env.get("ADMIN_ROLE_ID"),
                env.get("MODERATOR_ROLE_ID"),
                env.get("CONNECTED_CHAT_ROLE_ID"),
                env.get("DEPRECATED_WHITELIST_ROLE_ID"),
                env.get("DATABASE_URL"),
                env.get("DATABASE_USER"),
                env.get("DATABASE_PASSWORD"),
                Integer.parseInt(env.getOrDefault("WEBSOCKET_PORT", "8081")),
                env.getOrDefault("WELCOME_MESSAGE", "Welcome to the Minecraft community."),
                env.getOrDefault("RULES_MESSAGE", "Read the server rules before applying.")
        );
    }

    private static void require(Map<String, String> env, String key) {
        if (env.get(key) == null || env.get(key).isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + key);
        }
    }
}
