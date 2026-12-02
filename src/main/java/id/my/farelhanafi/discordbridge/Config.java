package id.my.farelhanafi.discordbridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** config/discordbridge.json */
public final class Config {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public String botToken = "";
    /** Main channel: chat in both directions, and the fallback for events. */
    public String channelId = "";
    /** Optional per-event channels. Empty = use channelId. */
    public String joinLeaveChannelId = "";
    public String deathChannelId = "";
    public String advancementChannelId = "";
    public String serverStatusChannelId = "";

    public boolean chatToDiscord = true;
    public boolean discordToChat = true;
    public boolean joinLeave = true;
    public boolean death = true;
    public boolean advancement = true;
    public boolean serverStatus = true;
    public boolean ignoreBots = true;

    /** Chat appears under the player's name and head. Needs the Manage Webhooks permission. */
    public boolean useWebhook = true;
    /** {name} and {uuid} are replaced. */
    public String avatarUrl = "https://mc-heads.net/avatar/{name}/128";

    /** Only used when the webhook is unavailable. */
    public String chatFormat = "**{player}**: {message}";
    // Embed texts
    public String joinText = "{player} bergabung ({online} online)";
    public String leaveText = "{player} keluar ({online} online)";
    public String deathText = "💀 {message}";
    public String advancementText = "{player} mendapat advancement {title}";
    public String startText = "✅ Server menyala";
    public String stopText = "🛑 Server mati";
    public String minecraftFormat = "[Discord] <{user}> {message}";

    public static Config load(Path path) throws IOException {
        if (Files.notExists(path)) {
            Config fresh = new Config();
            fresh.save(path);
            return fresh;
        }
        Config config = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), Config.class);
        return config != null ? config : new Config();
    }

    public void save(Path path) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Files.writeString(path, GSON.toJson(this), StandardCharsets.UTF_8);
    }

    public String channelOr(String specific) {
        return specific == null || specific.isBlank() ? channelId : specific;
    }
}
