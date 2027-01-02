package com.whitelistmanager.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import com.whitelistmanager.shared.WhitelistEntry;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Mod(WhitelistManagerMod.MOD_ID)
public final class WhitelistManagerMod {
    public static final String MOD_ID = "whitelistmanager";

    private static final Logger LOG = LogUtils.getLogger();
    private volatile ModWebSocketClient client;

    public WhitelistManagerMod(ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.COMMON, WhitelistManagerConfig.SPEC);
        NeoForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        enableWhitelist(event.getServer());
        String endpoint = WhitelistManagerConfig.ENDPOINT.get();
        String token = WhitelistManagerConfig.TOKEN.get();
        if (endpoint.isBlank() || token.isBlank()) {
            LOG.warn("Whitelist Manager is not connected: configure endpoint and token in config/whitelistmanager-common.toml");
            return;
        }

        MinecraftServer server = event.getServer();
        client = new ModWebSocketClient(
                endpoint,
                token,
                WhitelistManagerConfig.RECONNECT_SECONDS.get(),
                entries -> server.execute(() -> applyWhitelist(server, entries)),
                entry -> server.execute(() -> applyWhitelistUpdate(server, entry, true)),
                entry -> server.execute(() -> applyWhitelistUpdate(server, entry, false))
        );
        client.connect();
    }

    private void enableWhitelist(MinecraftServer server) {
        server.getPlayerList().setUsingWhiteList(true);
        server.setEnforceWhitelist(true);
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        ModWebSocketClient current = client;
        client = null;
        if (current != null) {
            current.close();
        }
    }

    private void applyWhitelist(MinecraftServer server, List<WhitelistEntry> entries) {
        Map<UUID, GameProfile> incoming = new HashMap<>();
        try {
            for (WhitelistEntry entry : entries) {
                if (entry == null || entry.minecraftUuid() == null) {
                    throw new IllegalArgumentException("Whitelist sync contains an incomplete entry");
                }
                if (!entry.active()) {
                    continue;
                }
                UUID uuid = UUID.fromString(entry.minecraftUuid());
                if (entry.minecraftName() == null
                        || !entry.minecraftName().matches("[A-Za-z0-9_]{3,16}")) {
                    throw new IllegalArgumentException("Invalid Minecraft name in whitelist sync");
                }
                if (incoming.putIfAbsent(uuid, new GameProfile(uuid, entry.minecraftName())) != null) {
                    throw new IllegalArgumentException("Duplicate UUID in whitelist sync: " + uuid);
                }
            }
        } catch (IllegalArgumentException error) {
            LOG.error("Rejected invalid whitelist sync; the existing whitelist was left unchanged", error);
            return;
        }

        UserWhiteList whitelist = server.getPlayerList().getWhiteList();
        enableWhitelist(server);
        if (!backupWhitelist(whitelist)) {
            return;
        }

        Map<UUID, GameProfile> existing;
        try {
            existing = readExistingWhitelist(whitelist.getFile().toPath());
        } catch (IOException | RuntimeException error) {
            LOG.error("Could not read the current whitelist; the sync was not applied", error);
            return;
        }

        try {
            for (Map.Entry<UUID, GameProfile> entry : existing.entrySet()) {
                if (!incoming.containsKey(entry.getKey())) {
                    whitelist.remove(entry.getValue());
                }
            }
            for (Map.Entry<UUID, GameProfile> entry : incoming.entrySet()) {
                GameProfile previous = existing.get(entry.getKey());
                if (previous == null || !previous.getName().equals(entry.getValue().getName())) {
                    if (previous != null) {
                        whitelist.remove(previous);
                    }
                    whitelist.add(new UserWhiteListEntry(entry.getValue()));
                }
            }
            whitelist.save();
        } catch (IOException error) {
            LOG.error("Could not persist the full whitelist sync", error);
            return;
        }

        for (Map.Entry<UUID, GameProfile> entry : existing.entrySet()) {
            if (!incoming.containsKey(entry.getKey())) {
                kickRemovedPlayer(server, entry.getKey());
            }
        }
        LOG.info("Applied full whitelist sync with {} active players", incoming.size());
    }

    private void applyWhitelistUpdate(MinecraftServer server, WhitelistEntry entry, boolean active) {
        GameProfile profile;
        try {
            profile = parseProfile(entry);
            if (entry.active() != active) {
                throw new IllegalArgumentException("Whitelist update active state does not match its type");
            }
        } catch (IllegalArgumentException error) {
            LOG.error("Rejected invalid whitelist update; the existing whitelist was left unchanged", error);
            return;
        }

        enableWhitelist(server);
        UserWhiteList whitelist = server.getPlayerList().getWhiteList();
        try {
            UserWhiteListEntry existing = whitelist.get(profile);
            if (active) {
                if (existing != null) {
                    whitelist.remove(profile);
                }
                whitelist.add(new UserWhiteListEntry(profile));
            } else {
                whitelist.remove(profile);
            }
            whitelist.save();
        } catch (IOException error) {
            LOG.error("Could not persist whitelist update for {}", profile.getId(), error);
            return;
        }

        if (!active) {
            kickRemovedPlayer(server, profile.getId());
        }
        LOG.info("Applied whitelist {} for {}", active ? "add" : "remove", profile.getId());
    }

    private GameProfile parseProfile(WhitelistEntry entry) {
        if (entry == null || entry.minecraftUuid() == null) {
            throw new IllegalArgumentException("Whitelist update contains an incomplete entry");
        }
        UUID uuid = UUID.fromString(entry.minecraftUuid());
        if (entry.minecraftName() == null || !entry.minecraftName().matches("[A-Za-z0-9_]{3,16}")) {
            throw new IllegalArgumentException("Invalid Minecraft name in whitelist update");
        }
        return new GameProfile(uuid, entry.minecraftName());
    }

    private void kickRemovedPlayer(MinecraftServer server, UUID uuid) {
        ServerPlayer player = server.getPlayerList().getPlayer(uuid);
        if (player != null) {
            player.connection.disconnect(Component.literal("You have been removed from the whitelist."));
        }
    }

    private Map<UUID, GameProfile> readExistingWhitelist(Path whitelistFile) throws IOException {
        Map<UUID, GameProfile> existing = new HashMap<>();
        if (!Files.exists(whitelistFile)) {
            return existing;
        }
        JsonElement parsed = JsonParser.parseString(Files.readString(whitelistFile));
        if (!parsed.isJsonArray()) {
            throw new JsonParseException("whitelist.json must contain a JSON array");
        }
        JsonArray entries = parsed.getAsJsonArray();
        for (JsonElement element : entries) {
            JsonObject entry = element.getAsJsonObject();
            UUID uuid = UUID.fromString(entry.get("uuid").getAsString());
            String name = entry.get("name").getAsString();
            existing.put(uuid, new GameProfile(uuid, name));
        }
        return existing;
    }

    private boolean backupWhitelist(UserWhiteList whitelist) {
        Path whitelistFile = whitelist.getFile().toPath();
        Path backupFile = whitelistFile.resolveSibling("whitelist.json.whitelistmanager-backup");
        if (!Files.exists(whitelistFile)) {
            return true;
        }
        if (Files.isRegularFile(backupFile)) {
            return true;
        }
        if (Files.exists(backupFile)) {
            LOG.error("Whitelist backup path exists but is not a regular file: {}", backupFile);
            return false;
        }
        try {
            Files.copy(whitelistFile, backupFile, StandardCopyOption.COPY_ATTRIBUTES);
            LOG.info("Backed up the pre-sync whitelist to {}", backupFile);
            return true;
        } catch (IOException error) {
            LOG.error("Could not back up whitelist.json; refusing to apply whitelist sync", error);
            return false;
        }
    }
}
