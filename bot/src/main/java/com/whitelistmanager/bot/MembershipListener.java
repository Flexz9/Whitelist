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


public final class MembershipListener extends ListenerAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(MembershipListener.class);

    private final BotConfig config;
    private final ApplicationRepository applications;
    private final WhitelistUpdateBroadcaster broadcasts;

    public MembershipListener(BotConfig config, Database database,
                              WhitelistUpdateBroadcaster broadcasts) {
        this.config = config;
        this.applications = new ApplicationRepository(database);
        this.broadcasts = broadcasts;
    }

    @Override
    public void onGuildMemberJoin(@NotNull GuildMemberJoinEvent event) {
        try {
            String discordUserId = event.getMember().getId();
            boolean changed = applications.restoreWhitelistLinkOnJoin(discordUserId);
            var link = applications.getWhitelistLink(discordUserId).filter(WhitelistEntry::active);
            if (changed) {
                link.ifPresent(broadcasts::broadcast);
            }

            if (link.isPresent()) {
                var whitelistRole = event.getGuild().getRoleById(config.whitelistRoleId());
                if (whitelistRole != null) {
                    event.getGuild().addRoleToMember(event.getMember(), whitelistRole)
                            .reason("Restore whitelist access after rejoining")
                            .queue();
                }
            }
        } catch (SQLException error) {
            LOG.error("Could not restore whitelist access for rejoining member {}",
                    event.getMember().getId(), error);
        }
    }

    @Override
    public void onGuildMemberRemove(@NotNull GuildMemberRemoveEvent event) {
        try {
            applications.closeOpenApplications(event.getUser().getId());
        } catch (SQLException error) {
            LOG.error("Could not close open applications for departing member {}", event.getUser().getId(), error);
        }
        setWhitelistLinkState(event.getUser().getId(), false);
    }

    @Override
    public void onGuildMemberRoleAdd(@NotNull GuildMemberRoleAddEvent event) {
        if (DiscordBot.isConfigured(config.whitelistRoleId())
                && event.getRoles().stream().anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            setWhitelistLinkRoleAdded(event.getMember().getId());
        }
    }

    @Override
    public void onGuildMemberRoleRemove(@NotNull GuildMemberRoleRemoveEvent event) {
        if (DiscordBot.isConfigured(config.whitelistRoleId())
                && event.getRoles().stream().anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            setWhitelistLinkRevoked(event.getMember().getId());
            EntryChannelListener.setConnectedChatRole(config, event.getMember(), false);
        }
    }

    private void setWhitelistLinkState(String discordUserId, boolean active) {
        try {
            if (applications.setWhitelistLinkActive(discordUserId, active)) {
                applications.getWhitelistLink(discordUserId)
                        .ifPresent(entry -> broadcasts.broadcast(entry, active));
            }
        } catch (SQLException error) {
            LOG.error("Could not update whitelist link state for member {}", discordUserId, error);
        }
    }

    private void setWhitelistLinkRoleAdded(String discordUserId) {
        try {
            if (applications.restoreWhitelistLink(discordUserId)) {
                applications.getWhitelistLink(discordUserId)
                        .ifPresent(entry -> broadcasts.broadcast(entry, true));
            }
        } catch (SQLException error) {
            LOG.error("Could not restore whitelist link for member {}", discordUserId, error);
        }
    }

    private void setWhitelistLinkRevoked(String discordUserId) {
        try {
            if (applications.revokeWhitelistLink(discordUserId)) {
                applications.getWhitelistLink(discordUserId)
                        .ifPresent(entry -> broadcasts.broadcast(entry, false));
            }
        } catch (SQLException error) {
            LOG.error("Could not revoke whitelist link for member {}", discordUserId, error);
        }
    }

    void reconcileWhitelistLinks(ReadyEvent event) {
        String guildId = config.discordGuildId();
        if (!DiscordBot.isConfigured(guildId)) {
            List<Guild> guilds = event.getJDA().getGuilds();
            if (guilds.size() != 1) {
                LOG.error("DISCORD_GUILD_ID must be configured to reconcile whitelist links at startup");
                return;
            }
            reconcileWhitelistLinks(guilds.getFirst());
            return;
        }

        Guild guild = event.getJDA().getGuildById(guildId);
        if (guild == null) {
            LOG.error("Configured Discord guild {} was not found; whitelist links were not reconciled", guildId);
            return;
        }
        reconcileWhitelistLinks(guild);
    }

    private void reconcileWhitelistLinks(Guild guild) {
        reconcileOpenApplications(guild);

        if (!DiscordBot.isConfigured(config.whitelistRoleId())) {
            LOG.error("WHITELIST_ROLE_ID is not configured; whitelist links were not reconciled");
            return;
        }
        if (guild.getRoleById(config.whitelistRoleId()) == null) {
            LOG.error("Whitelist role {} was not found in guild {}; whitelist links were not reconciled",
                    config.whitelistRoleId(), guild.getId());
            return;
        }

        try {
            for (ApplicationRepository.WhitelistLink link : applications.getWhitelistLinks()) {
                Member member = guild.getMemberById(link.discordUserId());
                if (member == null) {
                    if (applications.setWhitelistLinkActive(link.discordUserId(), false)) {
                        broadcasts.broadcast(link.entry(), false);
                    }
                    continue;
                }

                boolean hasWhitelistRole = DiscordBot.hasRole(member, config.whitelistRoleId());
                boolean restoredOnRejoin = !hasWhitelistRole
                        && applications.restoreWhitelistLinkOnRejoin(
                                link.discordUserId(), member.getTimeJoined().toInstant());
                boolean changed = hasWhitelistRole
                        ? applications.restoreWhitelistLink(link.discordUserId())
                        : restoredOnRejoin || applications.revokeWhitelistLink(link.discordUserId());
                if (changed) {
                    applications.getWhitelistLink(link.discordUserId())
                            .ifPresent(entry -> broadcasts.broadcast(
                                    entry, hasWhitelistRole || restoredOnRejoin));
                }
                if (restoredOnRejoin) {
                    guild.addRoleToMember(member, guild.getRoleById(config.whitelistRoleId()))
                            .reason("Restore whitelist access after rejoining while the bot was offline")
                            .queue();
                }
            }
        } catch (SQLException error) {
            LOG.error("Could not reconcile whitelist links with guild {}", guild.getId(), error);
        }
    }

    void reconcileOpenApplications(Guild guild) {
        try {
            for (String discordUserId : applications.getOpenApplicationDiscordUserIds()) {
                if (guild.getMemberById(discordUserId) == null) {
                    applications.closeOpenApplications(discordUserId);
                }
            }
        } catch (SQLException error) {
            LOG.error("Could not reconcile open applications with guild {}", guild.getId(), error);
        }
    }

}
