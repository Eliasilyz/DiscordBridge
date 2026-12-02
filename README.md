# Discord Bridge (Fabric 26.3, server-side)

Two-way chat, join/leave notifications, death alerts, advancements, and server status. No client-side mods required.

## Build
- Locally: Use JDK 25 + Gradle 9.7.1 and run `gradle build`. The JAR file will be located in `build/libs/`.
- Alternatively, push this folder to GitHub and download the JAR from the "Actions" tab (look for the `discordbridge` artifact).

## Discord Bot
1. Go to https://discord.com/developers/applications -> New Application -> Bot -> copy the token.
2. Enable the **Message Content Intent** (required).
3. Invite the bot with the `bot` scope and the following permissions: View Channel, Send Messages, Embed Links, and Manage Webhooks.
4. In Discord: Settings -> Advanced -> Developer Mode; then, right-click the desired channel and select "Copy Channel ID."

## Installation
1. Place the JAR file and the Fabric API into your `mods/` folder, then start the server once.
2. Configure `config/discordbridge.json` (set `botToken` and `channelId`).
3. Run `/discordbridge reload` (or restart the server).

## Commands (Admin)
- `/discordbridge reload`
- `/discordbridge channel <chat|joinleave|death|advancement|status> <channelId>`

Specific channels can be cleared by setting their `channelId` to an empty value. Messages from Discord to Minecraft are only accepted from the configured `channelId`.
Do not commit or share `config/discordbridge.json`, as it contains your bot token.

## Appearance
- Player chat is sent via a webhook (displaying the player's name and skin head). Webhooks are created automatically. If the "Manage Webhooks" permission is missing, messages will be sent by the bot itself.
- Join/leave notifications, death alerts, advancements, and server status are displayed as embeds.
- Skin heads are retrieved via `avatarUrl` (defaults to mc-heads.net, based on the player's name).