package com.whitelistmanager.mod;

import com.google.gson.Gson;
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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class ModWebSocketClient implements WebSocket.Listener {
    private static final Logger LOG = LogUtils.getLogger();
    private static final Gson GSON = new Gson();
    private static final Type WHITELIST_ENTRIES_TYPE = new TypeToken<List<WhitelistEntry>>() {
    }.getType();

    private final URI endpoint;
    private final String token;
    private final int reconnectSeconds;
    private final Consumer<List<WhitelistEntry>> onWhitelistSync;
    private final HttpClient client;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean connected = new AtomicBoolean();
    private final AtomicBoolean connecting = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final StringBuilder fragments = new StringBuilder();
    private volatile WebSocket socket;

    public ModWebSocketClient(String endpoint, String token, int reconnectSeconds,
                              Consumer<List<WhitelistEntry>> onWhitelistSync) {
        this.endpoint = URI.create(endpoint);
        this.token = token;
        this.reconnectSeconds = reconnectSeconds;
        this.onWhitelistSync = onWhitelistSync;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    public void connect() {
        if (started.compareAndSet(false, true)) {
            scheduler.scheduleWithFixedDelay(this::connectOnce, 0, reconnectSeconds, TimeUnit.SECONDS);
        }
    }

    private void connectOnce() {
        if (closed.get() || connected.get() || !connecting.compareAndSet(false, true)) {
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
                        } else if (closed.get()) {
                            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "server stopping");
                        } else {
                            socket = webSocket;
                            connected.set(true);
                        }
                    });
        } catch (RuntimeException error) {
            connecting.set(false);
            LOG.warn("Could not start the Whitelist Manager WebSocket connection to {}", endpoint, error);
        }
    }

    public void sendText(String payload) {
        WebSocket current = socket;
        if (current != null && connected.get()) {
            current.sendText(payload, true).whenComplete((ignored, error) -> {
                if (error != null) {
                    LOG.warn("Could not send a message to the Whitelist Manager bot", error);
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
            handleTextMessage(message);
        }
        webSocket.request(1);
        return null;
    }

    private void handleTextMessage(String json) {
        try {
            Optional<List<WhitelistEntry>> sync = parseWhitelistSync(json);
            sync.ifPresent(entries -> onWhitelistSync.accept(List.copyOf(entries)));
        } catch (RuntimeException error) {
            LOG.error("Could not process a WebSocket message from the Whitelist Manager bot", error);
        }
    }

    static Optional<List<WhitelistEntry>> parseWhitelistSync(String json) {
        ProtocolMessage message = GSON.fromJson(json, ProtocolMessage.class);
        if (message == null || !"whitelist_full_sync".equals(message.type())) {
            return Optional.empty();
        }
        Map<String, Object> payload = message.payload();
        if (payload == null || payload.get("entries") == null) {
            throw new JsonParseException("Whitelist sync message has no entries");
        }
        List<WhitelistEntry> entries = GSON.fromJson(
                GSON.toJson(payload.get("entries")),
                WHITELIST_ENTRIES_TYPE
        );
        if (entries == null) {
            throw new JsonParseException("Whitelist sync entries could not be parsed");
        }
        return Optional.of(entries);
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        if (socket == webSocket) {
            socket = null;
        }
        connected.set(false);
        connecting.set(false);
        LOG.info("Disconnected from the Whitelist Manager bot: {}", reason);
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        connected.set(false);
        connecting.set(false);
        if (socket == webSocket) {
            socket = null;
        }
        LOG.error("Whitelist Manager WebSocket error", error);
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
