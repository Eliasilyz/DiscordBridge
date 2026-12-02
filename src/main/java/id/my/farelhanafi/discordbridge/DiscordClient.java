package id.my.farelhanafi.discordbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Minimal Discord client (REST + Gateway) using only the JDK and Gson. */
public final class DiscordClient {
    static String api = "https://discord.com/api/v10"; // not final so tests can point elsewhere
    private static final String WEBHOOK_NAME = "DiscordBridge";
    private static final String GATEWAY = "wss://gateway.discord.gg/?v=10&encoding=json";
    /** GUILD_MESSAGES | MESSAGE_CONTENT */
    private static final int INTENTS = (1 << 9) | (1 << 15);

    private final String token;
    private final Consumer<JsonObject> onMessage;
    private final BiConsumer<String, Throwable> log;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ScheduledExecutorService gateway = Executors.newSingleThreadScheduledExecutor(daemon("discordbridge-gateway"));
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(500), daemon("discordbridge-sender"), new ThreadPoolExecutor.DiscardOldestPolicy());

    /** Per channel "id/token"; empty = unavailable. Only touched on the sender thread. */
    private final Map<String, Optional<String>> webhooks = new HashMap<>();
    private final Set<String> ownWebhookIds = ConcurrentHashMap.newKeySet();

    // Gateway state: only touched on the gateway thread.
    private WebSocket socket;
    private ScheduledFuture<?> heartbeat;
    private Long sequence;
    private boolean acked = true;
    private int generation;
    private int failures;
    private volatile boolean closed;

    public DiscordClient(String token, Consumer<JsonObject> onMessage, BiConsumer<String, Throwable> log) {
        this.token = token;
        this.onMessage = onMessage;
        this.log = log;
    }

    private static ThreadFactory daemon(String name) {
        return task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    // ---- REST ----

    /** Plain bot message. */
    public void send(String channelId, String content) {
        if (!accepts(channelId) || content.isBlank()) return;
        JsonObject body = message(content);
        sender.execute(() -> guard(() -> postAsBot(channelId, body)));
    }

    /** Message shown under the player's name and avatar; falls back to a bot message. */
    public void sendAs(String channelId, String username, String avatarUrl, String content, String fallback) {
        if (!accepts(channelId) || content.isBlank()) return;
        sender.execute(() -> guard(() -> {
            JsonObject body = message(content);
            body.addProperty("username", webhookName(username));
            body.addProperty("avatar_url", avatarUrl);
            for (int attempt = 0; attempt < 2; attempt++) {
                Optional<String> hook = webhook(channelId);
                if (hook.isEmpty()) break;
                HttpResponse<String> response = request("POST", "/webhooks/" + hook.get(), body, false);
                if (response.statusCode() < 300) return;
                if (response.statusCode() != 404) {
                    fail(channelId, response);
                    break;
                }
                webhooks.remove(channelId); // deleted in Discord: look it up again
            }
            postAsBot(channelId, message(fallback));
        }));
    }

    public void sendEmbed(String channelId, JsonObject embed) {
        if (!accepts(channelId)) return;
        JsonObject body = new JsonObject();
        JsonArray embeds = new JsonArray();
        embeds.add(embed);
        body.add("embeds", embeds);
        sender.execute(() -> guard(() -> postAsBot(channelId, body)));
    }

    public boolean isOwnWebhook(String webhookId) {
        return ownWebhookIds.contains(webhookId);
    }

    private boolean accepts(String channelId) {
        return !closed && channelId != null && channelId.matches("\\d{15,21}");
    }

    private static JsonObject message(String content) {
        // A zero-width space stops @everyone / @here from even being highlighted.
        String safe = content.replace("@everyone", "@\u200Beveryone").replace("@here", "@\u200Bhere");
        JsonObject body = new JsonObject();
        body.addProperty("content", safe.length() > 2000 ? safe.substring(0, 1997) + "..." : safe);
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray()); // players can never ping anyone
        body.add("allowed_mentions", mentions);
        return body;
    }

    /** Discord rejects webhook names containing "discord" or "clyde", or longer than 80. */
    static String webhookName(String name) {
        String safe = name.replaceAll("(?i)(d)(iscord)", "$1\u200B$2").replaceAll("(?i)(c)(lyde)", "$1\u200B$2");
        if (safe.isBlank()) return "Player";
        return safe.length() > 80 ? safe.substring(0, 80) : safe;
    }

    private interface Call {
        void run() throws Exception;
    }

    private void guard(Call call) {
        try {
            call.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.accept("Gagal kirim ke Discord", e);
        }
    }

    private void postAsBot(String channelId, JsonObject body) throws Exception {
        HttpResponse<String> response = request("POST", "/channels/" + channelId + "/messages", body, true);
        if (response.statusCode() >= 300) fail(channelId, response);
    }

    private void fail(String channelId, HttpResponse<String> response) {
        log.accept("Gagal kirim ke channel " + channelId + ": HTTP " + response.statusCode() + " " + response.body(), null);
    }

    /** Reuses our webhook in the channel or creates one. */
    private Optional<String> webhook(String channelId) throws Exception {
        Optional<String> cached = webhooks.get(channelId);
        if (cached != null) return cached;

        String path = "/channels/" + channelId + "/webhooks";
        HttpResponse<String> response = request("GET", path, null, true);
        JsonObject found = null;
        if (response.statusCode() == 200) {
            for (JsonElement element : JsonParser.parseString(response.body()).getAsJsonArray()) {
                JsonObject hook = element.getAsJsonObject();
                if (hook.has("token") && hook.has("name") && !hook.get("name").isJsonNull()
                        && hook.get("name").getAsString().equals(WEBHOOK_NAME)) {
                    found = hook;
                    break;
                }
            }
            if (found == null) {
                JsonObject body = new JsonObject();
                body.addProperty("name", WEBHOOK_NAME);
                response = request("POST", path, body, true);
                if (response.statusCode() < 300) found = JsonParser.parseString(response.body()).getAsJsonObject();
            }
        }
        if (found == null) {
            log.accept("Webhook tidak bisa dipakai (HTTP " + response.statusCode() + "). Beri bot izin Manage Webhooks lalu /discordbridge reload", null);
            // Remember only permission-type failures; server errors are retried next message.
            if (response.statusCode() < 500) webhooks.put(channelId, Optional.empty());
            return Optional.empty();
        }
        String id = found.get("id").getAsString();
        ownWebhookIds.add(id);
        Optional<String> hook = Optional.of(id + "/" + found.get("token").getAsString());
        webhooks.put(channelId, hook);
        return hook;
    }

    private HttpResponse<String> request(String method, String path, JsonObject body, boolean auth) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(api + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("User-Agent", "DiscordBot (https://farelhanafi.my.id, 1.1)")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body.toString()));
        if (auth) builder.header("Authorization", "Bot " + token);
        HttpRequest request = builder.build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        for (int retry = 0; retry < 2 && response.statusCode() == 429; retry++) {
            double wait = JsonParser.parseString(response.body()).getAsJsonObject().get("retry_after").getAsDouble();
            Thread.sleep((long) (wait * 1000) + 100);
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        }
        return response;
    }

    // ---- Gateway ----

    public void connect() {
        gateway.execute(this::open);
    }

    private void open() {
        if (closed) return;
        int current = ++generation;
        sequence = null;
        acked = true;
        http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .buildAsync(URI.create(GATEWAY), new Listener(current))
                .whenComplete((ws, error) -> onGateway(() -> {
                    if (error != null) {
                        log.accept("Gagal konek gateway Discord", error);
                        reconnect(current);
                    } else if (current == generation) {
                        socket = ws;
                    } else {
                        ws.abort();
                    }
                }));
    }

    private void onGateway(Runnable task) {
        if (!gateway.isShutdown()) gateway.execute(task);
    }

    private void reconnect(int from) {
        if (closed || from != generation) return;
        generation++; // ignore anything else from the old socket
        drop();
        long delay = Math.min(60, 5L << Math.min(failures++, 4));
        gateway.schedule(this::open, delay, TimeUnit.SECONDS);
    }

    private void drop() {
        if (heartbeat != null) heartbeat.cancel(false);
        if (socket != null) socket.abort();
        socket = null;
    }

    private void handle(WebSocket ws, int from, String raw) {
        if (from != generation) return;
        socket = ws;
        JsonObject payload = JsonParser.parseString(raw).getAsJsonObject();
        JsonElement s = payload.get("s");
        if (s != null && !s.isJsonNull()) sequence = s.getAsLong();

        switch (payload.get("op").getAsInt()) {
            case 10 -> { // HELLO
                long interval = payload.getAsJsonObject("d").get("heartbeat_interval").getAsLong();
                identify();
                heartbeat = gateway.scheduleAtFixedRate(() -> {
                    if (from != generation) return;
                    if (!acked) {
                        reconnect(from); // zombie connection
                        return;
                    }
                    acked = false;
                    beat();
                }, interval / 2, interval, TimeUnit.MILLISECONDS);
            }
            case 11 -> acked = true;
            case 1 -> beat();
            case 7, 9 -> reconnect(from);
            case 0 -> {
                String type = payload.get("t").getAsString();
                if (type.equals("READY")) {
                    failures = 0;
                    log.accept("Terhubung ke Discord", null);
                } else if (type.equals("MESSAGE_CREATE")) {
                    onMessage.accept(payload.getAsJsonObject("d"));
                }
            }
            default -> { }
        }
    }

    private void identify() {
        JsonObject properties = new JsonObject();
        properties.addProperty("os", "linux");
        properties.addProperty("browser", "discordbridge");
        properties.addProperty("device", "discordbridge");
        JsonObject data = new JsonObject();
        data.addProperty("token", token);
        data.addProperty("intents", INTENTS);
        data.add("properties", properties);
        JsonObject payload = new JsonObject();
        payload.addProperty("op", 2);
        payload.add("d", data);
        write(payload.toString());
    }

    private void beat() {
        write("{\"op\":1,\"d\":" + sequence + "}");
    }

    private void write(String text) {
        if (socket == null) return;
        try {
            socket.sendText(text, true).join();
        } catch (Exception e) {
            log.accept("Gagal kirim frame gateway", e);
            reconnect(generation);
        }
    }

    private final class Listener implements WebSocket.Listener {
        private final int id;
        private final StringBuilder buffer = new StringBuilder();

        private Listener(int id) {
            this.id = id;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String message = buffer.toString();
                buffer.setLength(0);
                onGateway(() -> {
                    try {
                        handle(ws, id, message);
                    } catch (Exception e) {
                        log.accept("Gagal memproses event Discord", e);
                    }
                });
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            onGateway(() -> {
                if (id != generation) return;
                // Configuration errors: retrying would not help.
                if (code == 4004 || code == 4013 || code == 4014) {
                    drop();
                    log.accept("Discord menolak koneksi (" + code + " " + reason + "). Cek token dan MESSAGE CONTENT INTENT, lalu /discordbridge reload", null);
                } else {
                    reconnect(id);
                }
            });
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            onGateway(() -> {
                log.accept("Error gateway Discord", error);
                reconnect(id);
            });
        }
    }

    /** Flushes queued messages (up to 5 s), then closes. */
    public void shutdown() {
        closed = true;
        sender.shutdown();
        try {
            if (!sender.awaitTermination(5, TimeUnit.SECONDS)) sender.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        onGateway(() -> {
            generation++;
            drop();
        });
        gateway.shutdown();
    }
}
