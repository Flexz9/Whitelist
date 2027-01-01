package com.whitelistmanager.mod;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModWebSocketClientTest {
    @Test
    void parsesWhitelistFullSyncIntoSharedEntries() {
        var entries = ModWebSocketClient.parseWhitelistSync("""
                {
                  "type": "whitelist_full_sync",
                  "instanceId": "c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8",
                  "payload": {
                    "entries": [
                      {
                        "minecraftUuid": "c1aa43fe-1715-4c65-99eb-3ec6fa8ccad8",
                        "minecraftName": "Steve",
                        "active": true
                      }
                    ]
                  }
                }
                """).orElseThrow();

        assertEquals(1, entries.size());
        assertEquals("Steve", entries.getFirst().minecraftName());
        assertTrue(entries.getFirst().active());
    }

    @Test
    void ignoresOtherProtocolMessages() {
        assertTrue(ModWebSocketClient.parseWhitelistSync("""
                {"type":"chat","payload":{"content":"hello"}}
                """).isEmpty());
    }
}
