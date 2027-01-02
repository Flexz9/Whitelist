package com.whitelistmanager.shared;

public record ProtocolMessage(
        String type,
        String instanceId,
        Object payload
) {
}
