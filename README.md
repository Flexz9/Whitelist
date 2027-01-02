# Minecraft Whitelist Manager

A Java 21 project for managing Minecraft whitelist applications through Discord. It includes a Discord bot backed by PostgreSQL, a WebSocket endpoint for Minecraft instances, and shared protocol models.

## Features

- Discord users submit whitelist applications with a Minecraft username. The bot resolves the Mojang profile and stores its canonical name and UUID.
- Admins and moderators vote on applications. Applications are approved when at least 70% of the server's staff approve; the bot then creates the whitelist link and assigns the configured whitelist role.
- Members with the configured legacy whitelist role can migrate through the application flow.
- The bot registers Minecraft instances through `/instance-create`, creates Discord channels for them, and gives the admin a one-time instance token. Admins can replace a token with `/instance-renew-token`.
- Authenticated instances receive the active whitelist on WebSocket connection and per-player add/remove updates while connected. The endpoint also accepts chat messages and batches of interaction logs.
- Flyway manages the PostgreSQL schema.

## Project layout

| Module | Purpose |
| --- | --- |
| `bot` | Discord bot, database access and migrations, instance WebSocket server |
| `shared` | Shared protocol and data types |
| `minecraft-mod` | NeoForge 1.21.1 server mod that connects over WebSocket and applies full whitelist syncs |

## Requirements

- Java 21
- Gradle (the repository does not currently include a Gradle wrapper)
- Docker with the Compose plugin, or a separately managed PostgreSQL database
- A Discord bot application and a Discord server where you can configure bot permissions and roles

## Configuration

Copy the example environment file and fill in the values:

```sh
cp .env.example .env
```

The sample database settings match the included local Compose service. Configure the Discord IDs and roles for the features you intend to use:

| Variable | Required | Purpose |
| --- | --- | --- |
| `DISCORD_TOKEN` | Yes | Discord bot token |
| `DATABASE_URL` | Yes | JDBC URL for PostgreSQL |
| `DATABASE_USER` | Yes | PostgreSQL username |
| `DATABASE_PASSWORD` | Yes | PostgreSQL password |
| `APPLICATION_ENTRY_CHANNEL_ID` | For the entry flow | Protected channel where the bot posts application instructions |
| `APPLICATIONS_CHANNEL_ID` | For staff review | Channel where new application embeds are posted |
| `WHITELIST_ROLE_ID` | For whitelist role assignment | Role assigned when an application is approved |
| `ADMIN_ROLE_ID` | For staff commands | Role allowed to create instances and vote on applications |
| `MODERATOR_ROLE_ID` | For staff voting | Additional role allowed to vote on applications |
| `CONNECTED_CHAT_ROLE_ID` | For connected-chat opt-in | Role controlled by the game-controller reaction |
| `DEPRECATED_WHITELIST_ROLE_ID` | For legacy migration | Existing role used to identify applications eligible for migration |
| `WEBSOCKET_PORT` | No | Instance WebSocket listen port; defaults to `8081` |
| `WELCOME_MESSAGE` | No | Custom entry-channel welcome; has a built-in default |
| `RULES_MESSAGE` | No | Custom entry-channel rules reminder; has a built-in default |

`DISCORD_GUILD_ID` identifies the guild used for startup reconciliation of whitelist roles. `SUPPORT_CHANNEL_ID` is present in `.env.example` but is not currently used by the bot.

The bot reads environment variables from its process; it does not load `.env` automatically. To load the file in a POSIX-compatible shell before running Gradle:

```sh
set -a
. ./.env
set +a
```

Optional `WELCOME_MESSAGE` and `RULES_MESSAGE` variables customize the entry-channel messages. They default to a short welcome and rules reminder.

Invite the Discord bot with permissions appropriate for the configured features, including managing roles, messages, channels, and bans. Enable the **Server Members Intent** in the Discord Developer Portal. Place the bot's highest role above roles it needs to assign.

## Run locally

Start the included PostgreSQL service:

```sh
docker compose up -d postgres
```

After loading `.env` as shown above, run the bot:

```sh
gradle :bot:run
```

On startup, the bot applies pending migrations and listens for Minecraft instance WebSocket connections on the configured port. To apply migrations without starting the Discord bot:

```sh
gradle :bot:run --args='--migrate-only'
```

The project uses a single initial schema migration. Existing development databases created with the earlier migrations must be recreated before running the bot.

Stop the database service with `docker compose down`. The database data is stored in the Compose volume and is retained when the service is stopped.

## Test with a local Minecraft server

Use a test Discord server for development. The entry-channel handler deletes messages posted there and bans their authors.

1. Create a Discord application and bot, enable **Server Members Intent** in the Developer Portal, and invite the bot to your test server with permissions to manage roles, channels, messages, and bans. In Discord, enable Developer Mode so you can copy the IDs of your server, channels, and roles.
2. Copy `.env.example` to `.env`. Put the bot token in `DISCORD_TOKEN` (not in the Minecraft mod config), and set `DISCORD_GUILD_ID`, `APPLICATION_ENTRY_CHANNEL_ID`, `APPLICATIONS_CHANNEL_ID`, `WHITELIST_ROLE_ID`, `ADMIN_ROLE_ID`, and `CONNECTED_CHAT_ROLE_ID` to IDs from the test server. Keep `.env` private; it is git-ignored.
3. From the repository root, start PostgreSQL and the bot. The bot command runs in the foreground:

   ```sh
   docker compose up -d postgres
   set -a
   . ./.env
   set +a
   gradle :bot:run
   ```

4. In another terminal, use an account with the configured admin role to run `/instance-create` in Discord. Save the one-time token from the private response.
5. Start the development NeoForge 1.21.1 dedicated server:

   ```sh
   gradle :minecraft-mod:runServer
   ```

   On its first run, stop the server after it creates `minecraft-mod/runs/server/eula.txt`, set `eula=true` in that file to accept Mojang's EULA, and start the run again. The development server's config is `minecraft-mod/runs/server/config/whitelistmanager-common.toml`; set `endpoint` to `ws://localhost:8081` and `token` to the token from `/instance-create`. Restart the server after changing the config.
6. Confirm the mod logs `Connected to the Whitelist Manager bot at ws://localhost:8081`. Keep the bot and server processes running while testing. The `runServer` task runs the mod from source, so no separate JAR installation is needed for this local test.

## Build and test

Run all module tests and build outputs with:

```sh
gradle test
gradle build
```

## Discord setup notes

- `APPLICATION_ENTRY_CHANNEL_ID` is the protected application entry channel. On startup, the bot replaces its recent messages with the welcome/rules text, an Apply button, and connected-chat instructions. Messages posted in this channel are deleted and cause the author to be banned.
- `APPLICATIONS_CHANNEL_ID` is where staff review application embeds. Staff need the configured admin or moderator role to vote; only admins can use `/instance-create` and `/instance-renew-token`.
- Applications expire after 14 days without a decision. A rejected application is closed before the applicant is banned.
- Members who leave the Discord server are removed from the active Minecraft whitelist, and any open application is closed. Their whitelist role and access are restored if they rejoin unless staff revoked the whitelist role; only adding the role again clears that revocation.
- On startup, the bot reconciles stored whitelist links against current guild membership and whitelist-role assignments, including changes made while it was offline.
- `CONNECTED_CHAT_ROLE_ID` is assigned or removed when a whitelisted member adds or removes the game-controller reaction (🎮) on the bot's entry-channel prompt. The bot posts this reaction in the entry channel.
- Instance `connected-chat` channels are visible only to members with the configured whitelist role.
- Keep the configured role IDs and channel IDs up to date if you rename or replace Discord roles or channels.

## Minecraft instance integration

Use `/instance-create` to register an instance and create its Discord channels. Install the JAR from `minecraft-mod/build/libs/` on the NeoForge 1.21.1 dedicated server, then set the bot's `ws://` or `wss://` endpoint and the returned instance token in `config/whitelistmanager-common.toml`. This common config is not synced to connecting clients, so the instance token remains server-side. To rotate a token, run `/instance-renew-token` with the instance name; the bot invalidates the old token, disconnects that instance, and returns the new token ephemerally. The mod reconnects automatically, enables the whitelist and whitelist enforcement, and applies full syncs and per-player add/remove updates on the server thread. Removed online players are kicked. Before applying the first full sync, it saves an existing `whitelist.json` as `whitelist.json.whitelistmanager-backup`; each full sync then replaces the active whitelist with the bot's approved entries.
