package com.whitelistmanager.bot;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.whitelistmanager.shared.ProtocolMessage;
import com.whitelistmanager.shared.WhitelistEntry;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class InstanceWebSocketServer extends WebSocketServer {
    private static final Logger LOG = LoggerFactory.getLogger(InstanceWebSocketServer.class);

    private final JDA jda;
    private final ObjectMapper mapper = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private final Map<WebSocket, UUID> connections = new ConcurrentHashMap<>();
    private final InstanceRepository instances;
    private final ApplicationRepository applications;

    public InstanceWebSocketServer(BotConfig config, Database database, JDA jda) {
        super(new InetSocketAddress(config.websocketPort()));
        this.jda = jda;
        this.instances = new InstanceRepository(database);
        this.applications = new ApplicationRepository(database);
        setConnectionLostTimeout(30);
    }

    @Override
    public void onOpen(WebSocket connection, ClientHandshake handshake) {
        String authorization = handshake.getFieldValue("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            connection.close(4401, "Missing instance token");
            return;
        }
        String token = authorization.substring("Bearer ".length()).trim();
        UUID instanceId = authenticate(token);
        if (instanceId == null) {
            connection.close(4401, "Invalid instance token");
            return;
        }
        connections.put(connection, instanceId);
        markOnline(instanceId, true);
        sendFullWhitelist(connection, instanceId);
    }

    private UUID authenticate(String token) {
        try {
            return instances.authenticateToken(token);
        } catch (SQLException error) {
            throw new IllegalStateException("Could not authenticate instance", error);
        }
    }

    private void markOnline(UUID instanceId, boolean online) {
        try {
            instances.setOnline(instanceId, online);
        } catch (SQLException error) {
            throw new IllegalStateException("Could not update instance state", error);
        }
    }

    private void sendFullWhitelist(WebSocket connection, UUID instanceId) {
        try {
            List<WhitelistEntry> entries = applications.getActiveWhitelistEntries();
            connection.send(mapper.writeValueAsString(new ProtocolMessage(
                    "whitelist_full_sync",
                    instanceId.toString(),
                    Map.of("entries", entries)
            )));
        } catch (Exception error) {
            throw new IllegalStateException("Could not send whitelist sync", error);
        }
    }

    @Override
    public void onClose(WebSocket connection, int code, String reason, boolean remote) {
        UUID instanceId = connections.remove(connection);
        if (instanceId != null) {
            markOnline(instanceId, false);
        }
    }

    @Override
    public void onMessage(WebSocket connection, String message) {
        UUID instanceId = connections.get(connection);
        if (instanceId == null) {
            connection.close(4401, "Not authenticated");
            return;
        }
        try {
            JsonNode root = mapper.readTree(message);
            String type = root.path("type").asText();
            if ("chat".equals(type)) {
                relayChat(instanceId, root.path("payload").path("content").asText());
            } else if ("interaction_log_batch".equals(type)) {
                instances.insertInteractionLogs(instanceId, root.path("payload").path("logs"));
            }
        } catch (Exception error) {
            connection.send("{\"type\":\"error\",\"payload\":{\"message\":\"Invalid message\"}}");
        }
    }

    @Override
    public void onMessage(WebSocket connection, ByteBuffer message) {
        onMessage(connection, new String(message.array(), java.nio.charset.StandardCharsets.UTF_8));
    }

    private void relayChat(UUID instanceId, String content) {
        try {
            String channelId = instances.getGeneralChannelId(instanceId);
            if (channelId != null) {
                jda.getTextChannelById(channelId).sendMessage(chatMessageData(content)).queue();
            }
        } catch (SQLException error) {
            throw new IllegalStateException("Could not relay chat", error);
        }
    }

    static MessageCreateData chatMessageData(String content) {
        return new MessageCreateBuilder()
                .setContent(content)
                .setAllowedMentions(List.of())
                .build();
    }

    public void broadcast(String message) {
        for (WebSocket connection : connections.keySet()) {
            try {
                connection.send(message);
            } catch (RuntimeException error) {
                LOG.error("Could not broadcast a message to an instance", error);
            }
        }
    }

    public void broadcastWhitelistUpdate(String type, WhitelistEntry entry) {
        if (!"whitelist_add".equals(type) && !"whitelist_remove".equals(type)) {
            throw new IllegalArgumentException("Unsupported whitelist update type: " + type);
        }
        if (entry == null) {
            throw new IllegalArgumentException("Whitelist update entry must not be null");
        }
        try {
            broadcast(mapper.writeValueAsString(new ProtocolMessage(type, null, entry)));
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Could not broadcast whitelist update", error);
        }
    }

    public int disconnectInstance(UUID instanceId) {
        int disconnected = 0;
        for (Map.Entry<WebSocket, UUID> entry : connections.entrySet()) {
            if (!instanceId.equals(entry.getValue())) {
                continue;
            }
            try {
                entry.getKey().close(4001, "Instance token renewed");
                disconnected++;
            } catch (RuntimeException error) {
                LOG.error("Could not disconnect renewed instance {}", instanceId, error);
            }
        }
        return disconnected;
    }

    @Override
    public void onError(WebSocket connection, Exception error) {
        LOG.error("WebSocket error for connection {}", connection, error);
    }

    @Override
    public void onStart() {
    }
}
