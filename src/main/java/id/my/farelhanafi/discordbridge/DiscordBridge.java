package id.my.farelhanafi.discordbridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DiscordBridge implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("discordbridge");
    private static final Pattern CUSTOM_EMOJI = Pattern.compile("<a?(:\\w+:)\\d+>");

    private static Path configPath;
    private static volatile Config config = new Config();
    private static volatile DiscordClient discord;
    private static volatile MinecraftServer server;

    @Override
    public void onInitialize() {
        configPath = FabricLoader.getInstance().getConfigDir().resolve("discordbridge.json");

        ServerLifecycleEvents.SERVER_STARTED.register(started -> {
            server = started;
            reload();
            Config c = config;
            if (c.serverStatus) sendEmbed(c.channelOr(c.serverStatusChannelId), embed(0x57F287, c.startText));
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(stopping -> {
            Config c = config;
            if (c.serverStatus) sendEmbed(c.channelOr(c.serverStatusChannelId), embed(0xED4245, c.stopText));
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(stopped -> {
            stopClient();
            server = null;
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, player, params) -> {
            Config c = config;
            if (!c.chatToDiscord) return;
            String name = player.getScoreboardName();
            String text = message.signedContent();
            String fallback = c.chatFormat.replace("{player}", escape(name)).replace("{message}", text);
            DiscordClient client = discord;
            if (client == null) return;
            if (c.useWebhook) client.sendAs(c.channelId, name, avatar(c, player), text, fallback);
            else client.send(c.channelId, fallback);
        });

        ServerPlayConnectionEvents.JOIN.register((handler, packetSender, s) -> {
            Config c = config;
            if (!c.joinLeave) return;
            // The joining player is not in the player list yet.
            ServerPlayer player = handler.getPlayer();
            sendEmbed(c.channelOr(c.joinLeaveChannelId), playerEmbed(c, player, 0x57F287, c.joinText
                    .replace("{player}", player.getScoreboardName())
                    .replace("{online}", String.valueOf(s.getPlayerCount() + 1))));
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, s) -> {
            Config c = config;
            if (!c.joinLeave) return;
            // The leaving player is still counted.
            ServerPlayer player = handler.getPlayer();
            sendEmbed(c.channelOr(c.joinLeaveChannelId), playerEmbed(c, player, 0xFEE75C, c.leaveText
                    .replace("{player}", player.getScoreboardName())
                    .replace("{online}", String.valueOf(Math.max(0, s.getPlayerCount() - 1)))));
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            Config c = config;
            if (!c.death || !(entity instanceof ServerPlayer player)) return;
            sendEmbed(c.channelOr(c.deathChannelId), playerEmbed(c, player, 0xED4245, c.deathText
                    .replace("{player}", player.getScoreboardName())
                    .replace("{message}", source.getLocalizedDeathMessage(player).getString())));
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> dispatcher.register(
                Commands.literal("discordbridge")
                        .requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
                        .then(Commands.literal("reload").executes(ctx -> {
                            boolean ok = reload();
                            reply(ctx.getSource(), ok ? "Config dimuat ulang" : "Gagal, cek log server");
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("channel")
                                .then(Commands.argument("type", StringArgumentType.word())
                                        .suggests((ctx, builder) -> {
                                            for (String t : new String[]{"chat", "joinleave", "death", "advancement", "status"}) builder.suggest(t);
                                            return builder.buildFuture();
                                        })
                                        .then(Commands.argument("id", StringArgumentType.word()).executes(ctx -> setChannel(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "type"),
                                                StringArgumentType.getString(ctx, "id"))))))));
    }

    /** Called from the mixin when an advancement is completed. */
    public static void onAdvancement(ServerPlayer player, AdvancementHolder holder) {
        Config c = config;
        if (!c.advancement) return;
        holder.value().display().ifPresent(display -> {
            if (!display.announceToChat()) return; // skips recipe unlocks and silent advancements
            JsonObject embed = playerEmbed(c, player, 0x5865F2, c.advancementText
                    .replace("{player}", player.getScoreboardName())
                    .replace("{title}", display.title().getString()));
            embed.addProperty("description", display.description().getString());
            sendEmbed(c.channelOr(c.advancementChannelId), embed);
        });
    }

    private static String avatar(Config c, ServerPlayer player) {
        // Names may contain spaces or other characters (Bedrock players), so encode them.
        String name = URLEncoder.encode(player.getScoreboardName(), StandardCharsets.UTF_8).replace("+", "%20");
        return c.avatarUrl.replace("{name}", name).replace("{uuid}", player.getUUID().toString());
    }

    private static JsonObject embed(int color, String description) {
        JsonObject embed = new JsonObject();
        embed.addProperty("color", color);
        embed.addProperty("description", description);
        return embed;
    }

    /** Embed headed by the player's head. Author names are plain text (no markdown). */
    private static JsonObject playerEmbed(Config c, ServerPlayer player, int color, String text) {
        JsonObject author = new JsonObject();
        author.addProperty("name", text.length() > 256 ? text.substring(0, 253) + "..." : text);
        author.addProperty("icon_url", avatar(c, player));
        JsonObject embed = new JsonObject();
        embed.addProperty("color", color);
        embed.add("author", author);
        return embed;
    }

    private static int setChannel(CommandSourceStack source, String type, String id) {
        if (!id.matches("\\d{15,21}")) {
            reply(source, "Channel ID tidak valid");
            return 0;
        }
        try {
            Config c = Config.load(configPath);
            switch (type) {
                case "chat" -> c.channelId = id;
                case "joinleave" -> c.joinLeaveChannelId = id;
                case "death" -> c.deathChannelId = id;
                case "advancement" -> c.advancementChannelId = id;
                case "status" -> c.serverStatusChannelId = id;
                default -> {
                    reply(source, "Tipe: chat, joinleave, death, advancement, status");
                    return 0;
                }
            }
            c.save(configPath);
            config = c;
            reply(source, "Channel " + type + " diset ke " + id);
            return 1;
        } catch (Exception e) {
            LOGGER.error("Gagal menyimpan config", e);
            reply(source, "Gagal menyimpan config, cek log");
            return 0;
        }
    }

    private static boolean reload() {
        try {
            config = Config.load(configPath);
        } catch (Exception e) {
            LOGGER.error("Config tidak bisa dibaca: {}", configPath, e);
            return false;
        }
        stopClient();
        if (config.botToken == null || config.botToken.isBlank()) {
            LOGGER.warn("botToken kosong. Isi {} lalu /discordbridge reload", configPath);
            return true;
        }
        DiscordClient client = new DiscordClient(config.botToken.trim(), DiscordBridge::onDiscordMessage, (text, error) -> {
            if (error == null) LOGGER.info(text);
            else LOGGER.warn(text, error);
        });
        discord = client;
        client.connect();
        return true;
    }

    private static void stopClient() {
        DiscordClient client = discord;
        discord = null;
        if (client != null) client.shutdown();
    }

    private static void onDiscordMessage(JsonObject data) {
        Config c = config;
        MinecraftServer current = server;
        if (current == null || !c.discordToChat) return;
        if (!data.get("channel_id").getAsString().equals(c.channelId)) return;

        JsonObject author = data.getAsJsonObject("author");
        // Webhooks count as bots.
        boolean bot = (author.has("bot") && author.get("bot").getAsBoolean()) || data.has("webhook_id");
        if (bot && c.ignoreBots) return;
        // Never echo our own player messages back into the game.
        DiscordClient client = discord;
        if (data.has("webhook_id") && client != null && client.isOwnWebhook(data.get("webhook_id").getAsString())) return;

        String text = data.get("content").getAsString();
        for (JsonElement element : data.getAsJsonArray("mentions")) {
            JsonObject user = element.getAsJsonObject();
            String id = user.get("id").getAsString();
            String name = "@" + user.get("username").getAsString();
            text = text.replace("<@" + id + ">", name).replace("<@!" + id + ">", name);
        }
        text = CUSTOM_EMOJI.matcher(text).replaceAll("$1");
        if (data.has("attachments") && !data.getAsJsonArray("attachments").isEmpty()) {
            text = (text + " [lampiran]").trim();
        }
        text = sanitize(text);
        if (text.isEmpty()) return;

        String line = c.minecraftFormat
                .replaceAll("\\{user}", Matcher.quoteReplacement(sanitize(displayName(data, author))))
                .replace("{message}", text.length() > 256 ? text.substring(0, 253) + "..." : text);
        current.execute(() -> current.getPlayerList().broadcastSystemMessage(Component.literal(line), false));
    }

    private static String displayName(JsonObject data, JsonObject author) {
        if (data.has("member")) {
            JsonElement nick = data.getAsJsonObject("member").get("nick");
            if (nick != null && !nick.isJsonNull()) return nick.getAsString();
        }
        JsonElement global = author.get("global_name");
        if (global != null && !global.isJsonNull()) return global.getAsString();
        return author.get("username").getAsString();
    }

    /** Removes formatting codes and line breaks from Discord text. */
    private static String sanitize(String text) {
        return text.replace("§", "").replaceAll("[\\r\\n\\t]+", " ").trim();
    }

    private static String escape(String text) {
        return text.replaceAll("([\\\\*_~`|])", "\\\\$1");
    }

    private static void sendEmbed(String channelId, JsonObject embed) {
        DiscordClient client = discord;
        if (client != null) client.sendEmbed(channelId, embed);
    }

    private static void reply(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal("[DiscordBridge] " + text), false);
    }
}
