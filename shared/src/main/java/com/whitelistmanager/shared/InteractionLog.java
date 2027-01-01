package com.whitelistmanager.shared;

public record InteractionLog(
        String minecraftUuid,
        String minecraftName,
        String action,
        String dimension,
        double x,
        double y,
        double z,
        String target,
        long occurredAtEpochMillis
) {
}
