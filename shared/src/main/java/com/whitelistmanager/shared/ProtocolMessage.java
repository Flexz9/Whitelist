package com.whitelistmanager.shared;

import java.util.Map;

public record ProtocolMessage(
        String type,
        String instanceId,
        Map<String, Object> payload
) {
}
