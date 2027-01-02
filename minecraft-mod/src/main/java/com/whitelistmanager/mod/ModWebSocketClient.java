package com.whitelistmanager.mod;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.mojang.logging.LogUtils;
import com.whitelistmanager.shared.ProtocolMessage;
import com.whitelistmanager.shared.WhitelistEntry;
import org.slf4j.Logger;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class ModWebSocketClient implements WebSocket.Listener {
    private static final Logger LOG = LogUtils.getLogger();
    private static final Gson GSON = new Gson();
    private static final int TOKEN_REJECTION_BACKOFF_SECONDS = 60;
    private static final int MAX_RECONNECT_SECONDS = 300;
    private static final int HEARTBEAT_INTERVAL_SECONDS = 30;
    private static final int HEARTBEAT_CHECK_SECONDS = 5;
    private static final int HEARTBEAT_TIMEOUT_SECONDS = 10;
    private static final Type WHITELIST_ENTRIES_TYPE = new TypeToken<List<WhitelistEntry>>() {
    }.getType();

    private final URI endpoint;
    private final String token;
    private final int reconnectSeconds;
    private final Consumer<List<WhitelistEntry>> onWhitelistSync;
    private final Consumer<WhitelistEntry> onWhitelistAdd;
    private final Consumer<WhitelistEntry> onWhitelistRemove;
    private final HttpClient client;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean connected = new AtomicBoolean();
    private final AtomicBoolean connecting = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean receivedMessage = new AtomicBoolean();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final StringBuilder fragments = new StringBuilder();
    private volatile WebSocket socket;
    private volatile long nextAttemptNanos;
    private volatile long lastPingNanos;
    private volatile long outstandingPingNanos;

    public ModWebSocketClient(String endpoint, String token, int reconnectSeconds,
                              Consumer<List<WhitelistEntry>> onWhitelistSync,
                              Consumer<WhitelistEntry> onWhitelistAdd,
                              Consumer<WhitelistEntry> onWhitelistRemove) {
        this.endpoint = URI.create(endpoint);
        this.token = token;
        this.reconnectSeconds = reconnectSeconds;
        this.onWhitelistSync = onWhitelistSync;
        this.onWhitelistAdd = onWhitelistAdd;
        this.onWhitelistRemove = onWhitelistRemove;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    public void connect() {
        if (started.compareAndSet(false, true)) {
            scheduler.scheduleWithFixedDelay(this::connectOnce, 0, reconnectSeconds, TimeUnit.SECONDS);
            scheduler.scheduleWithFixedDelay(
                    this::checkHeartbeat, HEARTBEAT_CHECK_SECONDS, HEARTBEAT_CHECK_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void connectOnce() {
        if (closed.get() || connected.get() || System.nanoTime() < nextAttemptNanos
                || !connecting.compareAndSet(false, true)) {
            return;
        }
        try {
            client.newWebSocketBuilder()
                    .header("Authorization", "Bearer " + token)
                    .connectTimeout(Duration.ofSeconds(10))
                    .buildAsync(endpoint, this)
                    .whenComplete((webSocket, error) -> {
                        connecting.set(false);
                        if (error != null) {
                            LOG.warn("Could not connect to the Whitelist Manager bot at {}", endpoint, error);
                            scheduleRetry(isTokenRejected(error));
                        } else if (closed.get()) {
                            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "server stopping");
                        }
                    });
        } catch (RuntimeException error) {
            connecting.set(false);
            LOG.warn("Could not start the Whitelist Manager WebSocket connection to {}", endpoint, error);
            scheduleRetry(isTokenRejected(error));
        }
    }

    public void sendText(String payload) {
        WebSocket current = socket;
        if (current != null && connected.get()) {
            current.sendText(payload, true).whenComplete((ignored, error) -> {
                if (error != null) {
                    LOG.warn("Could not send a message to the Whitelist Manager bot", error);
                    connectionFailed(current, error);
                }
            });
        }
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        if (closed.get()) {
            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "server stopping");
            return;
        }
        socket = webSocket;
        connected.set(true);
        connecting.set(false);
        receivedMessage.set(false);
        nextAttemptNanos = 0;
        lastPingNanos = System.nanoTime();
        outstandingPingNanos = 0;
        LOG.info("Connected to the Whitelist Manager bot at {}", endpoint);
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        String message = null;
        synchronized (fragments) {
            fragments.append(data);
            if (last) {
                message = fragments.toString();
                fragments.setLength(0);
            }
        }
        if (message != null) {
            if (socket == webSocket && receivedMessage.compareAndSet(false, true)) {
                consecutiveFailures.set(0);
            }
            handleTextMessage(message);
        }
        webSocket.request(1);
        return null;
    }

    private void handleTextMessage(String json) {
        try {
            ProtocolMessage message = GSON.fromJson(json, ProtocolMessage.class);
            Optional<List<WhitelistEntry>> sync = parseWhitelistSync(message);
            if (sync.isPresent()) {
                onWhitelistSync.accept(List.copyOf(sync.get()));
                return;
            }
            Optional<WhitelistEntry> add = parseWhitelistUpdate(message, "whitelist_add");
            if (add.isPresent()) {
                onWhitelistAdd.accept(add.get());
                return;
            }
            parseWhitelistUpdate(message, "whitelist_remove").ifPresent(onWhitelistRemove);
        } catch (RuntimeException error) {
            LOG.error("Could not process a WebSocket message from the Whitelist Manager bot", error);
        }
    }

    static Optional<List<WhitelistEntry>> parseWhitelistSync(String json) {
        return parseWhitelistSync(GSON.fromJson(json, ProtocolMessage.class));
    }

    private static Optional<List<WhitelistEntry>> parseWhitelistSync(ProtocolMessage message) {
        if (message == null || !"whitelist_full_sync".equals(message.type())) {
            return Optional.empty();
        }
        JsonObject payload = payloadObject(message);
        if (!payload.has("entries") || payload.get("entries").isJsonNull()) {
            throw new JsonParseException("Whitelist sync message has no entries");
        }
        List<WhitelistEntry> entries = GSON.fromJson(payload.get("entries"), WHITELIST_ENTRIES_TYPE);
        if (entries == null) {
            throw new JsonParseException("Whitelist sync entries could not be parsed");
        }
        return Optional.of(entries);
    }

    static Optional<WhitelistEntry> parseWhitelistAdd(String json) {
        return parseWhitelistUpdate(GSON.fromJson(json, ProtocolMessage.class), "whitelist_add");
    }

    static Optional<WhitelistEntry> parseWhitelistRemove(String json) {
        return parseWhitelistUpdate(GSON.fromJson(json, ProtocolMessage.class), "whitelist_remove");
    }

    private static Optional<WhitelistEntry> parseWhitelistUpdate(ProtocolMessage message, String expectedType) {
        if (message == null || !expectedType.equals(message.type())) {
            return Optional.empty();
        }
        JsonObject payload = payloadObject(message);
        if (!payload.has("minecraftUuid") || payload.get("minecraftUuid").isJsonNull()
                || !payload.has("minecraftName") || payload.get("minecraftName").isJsonNull()
                || !payload.has("active") || payload.get("active").isJsonNull()) {
            throw new JsonParseException("Whitelist update message has no Minecraft profile");
        }
        WhitelistEntry entry = GSON.fromJson(payload, WhitelistEntry.class);
        if (entry == null || entry.active() != "whitelist_add".equals(expectedType)) {
            throw new JsonParseException("Whitelist update message has an invalid active state");
        }
        return Optional.of(entry);
    }

    private static JsonObject payloadObject(ProtocolMessage message) {
        JsonElement payload = GSON.toJsonTree(message.payload());
        if (!payload.isJsonObject()) {
            throw new JsonParseException("Protocol message payload must be an object");
        }
        return payload.getAsJsonObject();
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        LOG.info("Disconnected from the Whitelist Manager bot: {}", reason);
        connectionFailed(webSocket, null, statusCode == 4401);
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        LOG.error("Whitelist Manager WebSocket error", error);
        connectionFailed(webSocket, error);
    }

    @Override
    public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
        if (socket == webSocket) {
            outstandingPingNanos = 0;
        }
        webSocket.request(1);
        return null;
    }

    private void checkHeartbeat() {
        if (closed.get() || !connected.get()) {
            return;
        }
        WebSocket current = socket;
        if (current == null) {
            return;
        }

        long now = System.nanoTime();
        long pingSentAt = outstandingPingNanos;
        if (heartbeatExpired(pingSentAt, now)) {
            LOG.warn("Whitelist Manager WebSocket heartbeat timed out; reconnecting");
            connectionFailed(current, null);
            current.abort();
            return;
        }
        if (pingSentAt == 0
                && now - lastPingNanos >= TimeUnit.SECONDS.toNanos(HEARTBEAT_INTERVAL_SECONDS)) {
            outstandingPingNanos = now;
            lastPingNanos = now;
            try {
                current.sendPing(ByteBuffer.allocate(0)).whenComplete((ignored, error) -> {
                    if (error != null) {
                        LOG.warn("Could not send a Whitelist Manager WebSocket heartbeat", error);
                        connectionFailed(current, error);
                    }
                });
            } catch (RuntimeException error) {
                LOG.warn("Could not send a Whitelist Manager WebSocket heartbeat", error);
                connectionFailed(current, error);
            }
        }
    }

    private void connectionFailed(WebSocket failedSocket, Throwable error) {
        connectionFailed(failedSocket, error, false);
    }

    private void connectionFailed(WebSocket failedSocket, Throwable error, boolean tokenRejected) {
        if (closed.get() || socket != failedSocket) {
            return;
        }
        socket = null;
        connected.set(false);
        connecting.set(false);
        outstandingPingNanos = 0;
        scheduleRetry(tokenRejected || isTokenRejected(error));
    }

    private void scheduleRetry(boolean tokenRejected) {
        if (closed.get()) {
            return;
        }
        int failures = consecutiveFailures.incrementAndGet();
        long delaySeconds = retryDelaySeconds(reconnectSeconds, failures, tokenRejected);
        nextAttemptNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(delaySeconds);
        LOG.info("Will retry the Whitelist Manager WebSocket connection in {} seconds", delaySeconds);
    }

    private static boolean isTokenRejected(Throwable error) {
        while (error != null) {
            if (error instanceof WebSocketHandshakeException handshakeError) {
                int statusCode = handshakeError.getResponse().statusCode();
                return statusCode == 401 || statusCode == 403;
            }
            error = error.getCause();
        }
        return false;
    }

    static long retryDelaySeconds(int reconnectSeconds, int failures, boolean tokenRejected) {
        long initialDelay = tokenRejected
                ? Math.max(reconnectSeconds, TOKEN_REJECTION_BACKOFF_SECONDS)
                : reconnectSeconds;
        int exponent = Math.min(Math.max(failures - 1, 0), 30);
        return Math.min(MAX_RECONNECT_SECONDS, initialDelay * (1L << exponent));
    }

    static boolean heartbeatExpired(long pingSentAtNanos, long nowNanos) {
        return pingSentAtNanos != 0
                && nowNanos - pingSentAtNanos >= TimeUnit.SECONDS.toNanos(HEARTBEAT_TIMEOUT_SECONDS);
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connected.set(false);
        scheduler.shutdownNow();
        WebSocket current = socket;
        socket = null;
        if (current != null) {
            current.sendClose(WebSocket.NORMAL_CLOSURE, "server stopping")
                    .whenComplete((ignored, error) -> {
                        if (error != null) {
                            LOG.warn("Could not close the Whitelist Manager WebSocket cleanly", error);
                        }
                    });
        }
    }
}
