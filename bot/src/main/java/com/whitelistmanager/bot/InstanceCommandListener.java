package com.whitelistmanager.bot;

import com.whitelistmanager.shared.WhitelistEntry;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleAddEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleRemoveEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent;
import net.dv8tion.jda.api.events.message.react.GenericMessageReactionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.EmbedBuilder;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.UUID;


public final class InstanceCommandListener extends ListenerAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(InstanceCommandListener.class);

    private final BotConfig config;
    private final InstanceRepository instances;
    private volatile InstanceWebSocketServer webSocketServer;

    public InstanceCommandListener(BotConfig config, Database database) {
        this.config = config;
        this.instances = new InstanceRepository(database);
    }

    void setWebSocketServer(InstanceWebSocketServer webSocketServer) {
        this.webSocketServer = webSocketServer;
    }

    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        if (event.getName().equals("instance-renew-token")) {
            handleInstanceTokenRenewal(event);
            return;
        }
        if (!event.getName().equals("instance-create")) {
            return;
        }
        if (!DiscordBot.hasRole(event.getMember(), config.adminRoleId())) {
            event.reply("Only admins can register instances.").setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue();
        try {
            String ip = event.getOption("ip").getAsString();
            int port = event.getOption("port").getAsInt();
            String name = event.getOption("name").getAsString();
            String modpack = event.getOption("modpack").getAsString();
            var guild = event.getGuild();
            if (!DiscordBot.isConfigured(config.whitelistRoleId())) {
                throw new IllegalStateException("WHITELIST_ROLE_ID must be configured for connected-chat permissions");
            }
            var whitelistRole = guild.getRoleById(config.whitelistRoleId());
            if (whitelistRole == null) {
                throw new IllegalStateException("Configured whitelist role was not found");
            }
            if (!DiscordBot.isConfigured(config.connectedChatRoleId())) {
                throw new IllegalStateException("CONNECTED_CHAT_ROLE_ID must be configured");
            }
            var connectedChatRole = guild.getRoleById(config.connectedChatRoleId());
            if (connectedChatRole == null) {
                throw new IllegalStateException("Configured connected chat role was not found");
            }

            InstanceRepository.CreatedInstance instance = instances.create(name, ip, port, modpack);
            var category = guild.createCategory(name).complete();
            var general = category.createTextChannel("general").complete();
            var info = category.createTextChannel("info").complete();
            var connectedChatOverrides = EntryChannelListener.connectedChatPermissionOverrides(
                    guild.getSelfMember(), guild.getPublicRole(), whitelistRole, connectedChatRole);
            var connectedChatAction = category.createTextChannel("connected-chat");
            connectedChatOverrides.forEach(override -> connectedChatAction.addPermissionOverride(
                    override.holder(), override.allowed(), override.denied()));
            TextChannel connected = connectedChatAction.complete();
            info.sendMessage("Server: " + ip + ":" + port).queue();
            instances.updateDiscordChannels(instance.id(), category.getId(), general.getId(),
                    info.getId(), connected.getId());

            event.getHook().sendMessage("Instance created. Configure the mod with this token: `" + instance.token() + "`")
                    .queue();
        } catch (Exception error) {
            LOG.error("Could not create Minecraft instance", error);
            event.getHook().sendMessage("Instance creation failed.").queue();
        }
    }

    private void handleInstanceTokenRenewal(SlashCommandInteractionEvent event) {
        if (!DiscordBot.hasRole(event.getMember(), config.adminRoleId())) {
            event.reply("Only admins can renew instance tokens.").setEphemeral(true).queue();
            return;
        }

        InstanceWebSocketServer currentWebSocketServer = webSocketServer;
        if (currentWebSocketServer == null) {
            event.reply("Instance connections are not available right now.")
                    .setEphemeral(true)
                    .queue();
            return;
        }

        event.deferReply(true).queue();
        String instanceName = event.getOption("name").getAsString();
        try {
            var renewed = instances.renewToken(instanceName);
            if (renewed.isEmpty()) {
                event.getHook().sendMessage("No instance named `" + instanceName + "` was found.")
                        .queue();
                return;
            }

            InstanceRepository.CreatedInstance instance = renewed.get();
            currentWebSocketServer.disconnectInstance(instance.id());
            event.getHook().sendMessage("Token renewed for `" + instanceName
                            + "`. Configure the instance with this token: `" + instance.token() + "`")
                    .queue();
        } catch (Exception error) {
            LOG.error("Could not renew token for instance {}", instanceName, error);
            event.getHook().sendMessage("Instance token renewal failed.").queue();
        }
    }

}
