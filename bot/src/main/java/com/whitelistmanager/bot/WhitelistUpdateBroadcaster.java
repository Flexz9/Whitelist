package com.whitelistmanager.bot;

import com.whitelistmanager.shared.WhitelistEntry;

public final class WhitelistUpdateBroadcaster {
    private volatile InstanceWebSocketServer webSocketServer;

    public void setWebSocketServer(InstanceWebSocketServer webSocketServer) {
        this.webSocketServer = webSocketServer;
    }

    public void broadcast(WhitelistEntry entry) {
        broadcast(entry, true);
    }

    public void broadcast(WhitelistEntry entry, boolean active) {
        InstanceWebSocketServer current = webSocketServer;
        if (current != null) {
            current.broadcastWhitelistUpdate(
                    active ? "whitelist_add" : "whitelist_remove",
                    new WhitelistEntry(entry.minecraftUuid(), entry.minecraftName(), active)
            );
        }
    }
}
