package com.whitelistmanager.mod;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ModWebSocketClient implements WebSocket.Listener {
    private final URI endpoint;
    private final String token;
    private final HttpClient client;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean connected = new AtomicBoolean();
    private WebSocket socket;

    public ModWebSocketClient(String endpoint, String token) {
        this.endpoint = URI.create(endpoint);
        this.token = token;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    public void connect() {
        scheduler.scheduleWithFixedDelay(this::connectOnce, 0, 5, TimeUnit.SECONDS);
    }

    private void connectOnce() {
        if (connected.get()) {
            return;
        }
        client.newWebSocketBuilder()
                .header("Authorization", "Bearer " + token)
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(endpoint, this)
                .whenComplete((webSocket, error) -> {
                    if (error == null) {
                        socket = webSocket;
                        connected.set(true);
                    }
                });
    }

    public void sendText(String payload) {
        WebSocket current = socket;
        if (current != null && connected.get()) {
            current.sendText(payload, true);
        }
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        connected.set(true);
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        connected.set(false);
        socket = null;
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        connected.set(false);
        socket = null;
    }

    public void close() {
        connected.set(false);
        scheduler.shutdownNow();
        if (socket != null) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
        }
    }
}
