package com.whitelistmanager.bot;

import com.whitelistmanager.shared.WhitelistEntry;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.IPermissionHolder;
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


public final class EntryChannelListener extends ListenerAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(EntryChannelListener.class);
    private static final String CONNECTED_CHAT_EMOJI = "\uD83C\uDFAE";

    private final BotConfig config;
    private final ModerationActionRepository moderationActions;
    private final InstanceRepository instances;
    private volatile String connectedChatMessageId;

    public EntryChannelListener(BotConfig config, Database database) {
        this.config = config;
        this.moderationActions = new ModerationActionRepository(database);
        this.instances = new InstanceRepository(database);
    }

    private void postEntryChannelMessages(TextChannel entry) {
        entry.sendMessage(config.welcomeMessage()).queue();
        entry.sendMessage(config.rulesMessage()).queue();
        entry.sendMessage("Post an application to join the Minecraft servers.")
                .setActionRow(Button.primary("minecraft_apply", "Apply"))
                .queue();
        entry.sendMessage("React with " + CONNECTED_CHAT_EMOJI + " to join the connected game chat.")
                .queue(message -> {
                    connectedChatMessageId = message.getId();
                    message.addReaction(Emoji.fromUnicode(CONNECTED_CHAT_EMOJI)).queue();
                });
    }

    private CompletableFuture<Void> purgeEntryChannel(TextChannel entry) {
        return purgeEntryChannel(entry.getHistory());
    }

    private CompletableFuture<Void> purgeEntryChannel(MessageHistory history) {
        return history.retrievePast(100).submit().thenCompose(messages -> {
            CompletableFuture<?>[] deletions = messages.stream()
                    .map(message -> message.delete()
                            .reason("Protected entry channel startup purge")
                            .submit()
                            .handle((ignored, error) -> {
                                if (error != null) {
                                    LOG.debug("Could not purge entry message {}", message.getId(), error);
                                }
                                return null;
                            }))
                    .toArray(CompletableFuture[]::new);
            return CompletableFuture.allOf(deletions).thenCompose(ignored ->
                    messages.size() == 100
                            ? purgeEntryChannel(history)
                            : CompletableFuture.completedFuture(null));
        });
    }

    void updateConnectedChatPermissions(ReadyEvent event) {
        if (!DiscordBot.isConfigured(config.connectedChatRoleId()) || !DiscordBot.isConfigured(config.whitelistRoleId())) {
            LOG.error("CONNECTED_CHAT_ROLE_ID and WHITELIST_ROLE_ID must be configured; "
                    + "connected-chat channels were not updated");
            return;
        }

        try {
            for (String channelId : instances.getConnectedChannelIds()) {
                TextChannel channel = event.getJDA().getTextChannelById(channelId);
                if (channel == null) {
                    LOG.warn("Connected-chat channel {} was not found", channelId);
                    continue;
                }
                applyConnectedChatPermissions(config, channel);
            }
        } catch (SQLException error) {
            LOG.error("Could not load connected-chat channels for permission updates", error);
        }
    }

    static void applyConnectedChatPermissions(BotConfig config, TextChannel channel) {
        var guild = channel.getGuild();
        var connectedChatRole = guild.getRoleById(config.connectedChatRoleId());
        var whitelistRole = guild.getRoleById(config.whitelistRoleId());
        if (connectedChatRole == null) {
            LOG.error("Connected chat role {} was not found in guild {}",
                    config.connectedChatRoleId(), guild.getId());
            return;
        }
        if (whitelistRole == null) {
            LOG.error("Whitelist role {} was not found in guild {}", config.whitelistRoleId(), guild.getId());
            return;
        }

        List<ConnectedChatPermissionOverride> overrides = connectedChatPermissionOverrides(
                guild.getSelfMember(), guild.getPublicRole(), whitelistRole, connectedChatRole);
        ConnectedChatPermissionOverride botOverride = overrides.get(0);
        channel.upsertPermissionOverride(botOverride.holder())
                .setPermissions(botOverride.allowed(), botOverride.denied())
                .queue(ignored -> overrides.subList(1, overrides.size())
                                .forEach(override -> applyConnectedChatPermissionOverride(channel, override)),
                        error -> LOG.error("Could not grant the bot access to connected-chat channel {}",
                                channel.getId(), error));
    }

    static List<ConnectedChatPermissionOverride> connectedChatPermissionOverrides(
            IPermissionHolder bot, IPermissionHolder everyone, IPermissionHolder whitelistRole,
            IPermissionHolder connectedChatRole) {
        List<Permission> channelPermissions = List.of(
                Permission.VIEW_CHANNEL,
                Permission.MESSAGE_SEND,
                Permission.MESSAGE_HISTORY
        );
        return List.of(
                new ConnectedChatPermissionOverride(bot, channelPermissions, List.of()),
                new ConnectedChatPermissionOverride(everyone, List.of(), List.of(Permission.VIEW_CHANNEL)),
                new ConnectedChatPermissionOverride(whitelistRole, List.of(), List.of(Permission.VIEW_CHANNEL)),
                new ConnectedChatPermissionOverride(connectedChatRole, channelPermissions, List.of())
        );
    }

    static void applyConnectedChatPermissionOverride(
            TextChannel channel, ConnectedChatPermissionOverride override) {
        channel.upsertPermissionOverride(override.holder())
                .setPermissions(override.allowed(), override.denied())
                .queue(null, error -> LOG.error("Could not apply connected-chat permissions for holder {} in channel {}",
                        override.holder().getId(), channel.getId(), error));
    }

    static record ConnectedChatPermissionOverride(
            IPermissionHolder holder, List<Permission> allowed, List<Permission> denied) {
    }


    void initializeEntryChannel(ReadyEvent event) {
        if (!DiscordBot.isConfigured(config.entryChannelId())) {
            LOG.warn("APPLICATION_ENTRY_CHANNEL_ID is not configured");
            return;
        }

        TextChannel entry = event.getJDA().getTextChannelById(config.entryChannelId());
        if (entry == null) {
            LOG.error("Configured entry channel {} was not found", config.entryChannelId());
            return;
        }

        purgeEntryChannel(entry).whenComplete((ignored, error) -> {
            if (error != null) {
                LOG.error("Could not purge entry channel before posting startup messages", error);
                return;
            }
            postEntryChannelMessages(entry);
        });
    }

    @Override
    public void onMessageReceived(@NotNull MessageReceivedEvent event) {
        if (!event.isFromGuild()
                || event.getAuthor().isBot()
                || !DiscordBot.isConfigured(config.entryChannelId())
                || !event.getChannel().getId().equals(config.entryChannelId())) {
            return;
        }

        event.getMessage().delete().reason("Messages are not allowed in the protected entry channel").queue();

        Member author = event.getMember();
        Member selfMember = event.getGuild().getSelfMember();
        if (author == null
                || !selfMember.hasPermission(Permission.BAN_MEMBERS)
                || !selfMember.canInteract(author)) {
            return;
        }

        event.getGuild().ban(event.getAuthor(), 0, TimeUnit.SECONDS)
                .reason("Posted a message in the protected entry channel")
                .queue(
                        ignored -> {
                            try {
                                moderationActions.recordSuccessfulEntryBan(
                                        event.getAuthor().getId(),
                                        event.getGuild().getId(),
                                        event.getChannel().getId()
                                );
                            } catch (SQLException error) {
                                LOG.error("Could not record entry-channel ban for {}",
                                        event.getAuthor().getId(), error);
                            }
                        },
                        error -> LOG.debug("Skipped entry-channel ban for {}: {}", event.getAuthor().getId(), error.getMessage())
                );
    }

    @Override
    public void onMessageReactionAdd(@NotNull MessageReactionAddEvent event) {
        if (event.getUser().isBot() || !isConnectedChatReaction(event)) {
            return;
        }
        Member member = event.getMember();
        if (DiscordBot.hasRole(member, config.whitelistRoleId())) {
            setConnectedChatRole(config, member, true);
        }
    }

    @Override
    public void onMessageReactionRemove(@NotNull MessageReactionRemoveEvent event) {
        if (!isConnectedChatReaction(event)) {
            return;
        }
        Member member = event.getGuild().getMemberById(event.getUserId());
        setConnectedChatRole(config, member, false);
    }

    private boolean isConnectedChatReaction(GenericMessageReactionEvent event) {
        return DiscordBot.isConfigured(config.connectedChatRoleId())
                && connectedChatMessageId != null
                && connectedChatMessageId.equals(event.getMessageId())
                && event.getReaction().getEmoji().getName().equals(CONNECTED_CHAT_EMOJI);
    }

    static void setConnectedChatRole(BotConfig config, Member member, boolean enabled) {
        if (member == null || !DiscordBot.isConfigured(config.connectedChatRoleId())) {
            return;
        }
        net.dv8tion.jda.api.entities.Role role = member.getGuild().getRoleById(config.connectedChatRoleId());
        if (role == null) {
            LOG.warn("Connected chat role {} was not found", config.connectedChatRoleId());
            return;
        }
        if (enabled) {
            member.getGuild().addRoleToMember(member, role).reason("Connected chat reaction").queue();
        } else {
            member.getGuild().removeRoleFromMember(member, role).reason("Connected chat reaction removed").queue();
        }
    }

}
