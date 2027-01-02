package com.whitelistmanager.mod;

import net.neoforged.neoforge.common.ModConfigSpec;

import java.net.URI;

public final class WhitelistManagerConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.ConfigValue<String> ENDPOINT = BUILDER
            .comment("Bot WebSocket endpoint (use wss:// when connecting over the public internet)")
            .define("endpoint", "ws://localhost:8081", WhitelistManagerConfig::isWebSocketEndpoint);
    public static final ModConfigSpec.ConfigValue<String> TOKEN = BUILDER
            .comment("Instance token returned by the bot's /instance-create command")
            .define("token", "");
    public static final ModConfigSpec.IntValue RECONNECT_SECONDS = BUILDER
            .comment("Base retry delay; rejected tokens wait at least 60 seconds")
            .defineInRange("reconnect-seconds", 5, 1, 300);

    public static final ModConfigSpec SPEC = BUILDER.build();

    private static boolean isWebSocketEndpoint(Object value) {
        if (!(value instanceof String endpoint)) {
            return false;
        }
        try {
            URI uri = URI.create(endpoint);
            return ("ws".equalsIgnoreCase(uri.getScheme()) || "wss".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private WhitelistManagerConfig() {
    }
}
