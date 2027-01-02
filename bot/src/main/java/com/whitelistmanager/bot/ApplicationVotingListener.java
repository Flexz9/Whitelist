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


public final class ApplicationVotingListener extends ListenerAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(ApplicationVotingListener.class);

    private final BotConfig config;
    private final ApplicationRepository applications;
    private final MinecraftProfileResolver profiles;
    private final WhitelistUpdateBroadcaster broadcasts;

    public ApplicationVotingListener(BotConfig config, Database database,
                                     WhitelistUpdateBroadcaster broadcasts) {
        this.config = config;
        this.applications = new ApplicationRepository(database);
        this.profiles = new MinecraftProfileResolver();
        this.broadcasts = broadcasts;
    }

    @Override
    public void onButtonInteraction(@NotNull ButtonInteractionEvent event) {
        if (event.getComponentId().equals("minecraft_apply")) {
            openApplicationModal(event);
            return;
        }
        if (event.getComponentId().startsWith("application_approve:")
                || event.getComponentId().startsWith("application_reject:")) {
            handleApplicationVote(event);
        }
    }

    private void openApplicationModal(ButtonInteractionEvent event) {
        TextInput minecraftName = TextInput.create("minecraft_name", "Minecraft name", TextInputStyle.SHORT)
                .setRequired(true)
                .setMinLength(3)
                .setMaxLength(16)
                .build();
        Modal modal = Modal.create("minecraft_application", "Minecraft application")
                .addActionRow(minecraftName)
                .build();
        event.replyModal(modal).queue();
    }

    @Override
    public void onModalInteraction(@NotNull ModalInteractionEvent event) {
        if (!event.getModalId().equals("minecraft_application")) {
            return;
        }
        String minecraftName = event.getValue("minecraft_name").getAsString();
        event.deferReply(true).queue();
        try {
            if (applications.hasOpenApplication(event.getUser().getId())) {
                event.getHook().sendMessage("You already have an open application.").setEphemeral(true).queue();
                return;
            }
            if (!MinecraftProfileResolver.isValidName(minecraftName)) {
                event.getHook().sendMessage("That is not a valid Minecraft name.").setEphemeral(true).queue();
                return;
            }
            var profile = profiles.resolve(minecraftName).orElse(null);
            if (profile == null) {
                event.getHook().sendMessage("That Minecraft name could not be found.").setEphemeral(true).queue();
                return;
            }
            UUID minecraftUuid = UUID.fromString(profile.uuid());
            if (applications.isMinecraftUuidLinkedToAnotherUser(minecraftUuid, event.getUser().getId())) {
                event.getHook().sendMessage(
                                "That Minecraft account is already linked to another Discord user. "
                                        + "Please contact staff if you think this is an error.")
                        .setEphemeral(true)
                        .queue();
                return;
            }
            if (applications.hasOpenApplicationForMinecraftUuid(minecraftUuid)) {
                event.getHook().sendMessage(
                                "There is already an open application for that Minecraft account.")
                        .setEphemeral(true)
                        .queue();
                return;
            }

            boolean deprecated = event.getMember() != null
                    && DiscordBot.hasRole(event.getMember(), config.deprecatedWhitelistRoleId());
            boolean staffRevoked = deprecated
                    && applications.isWhitelistLinkStaffRevoked(event.getUser().getId());
            boolean autoApproveDeprecated = ApplicationPolicy.shouldAutoApproveDeprecatedMigration(
                    deprecated, staffRevoked);
            UUID applicationId = applications.submit(
                    event.getUser().getId(),
                    profile.name(),
                    minecraftUuid,
                    "{}",
                    deprecated
            );
            if (autoApproveDeprecated) {
                if (!applications.approve(applicationId, event.getUser().getId(), profile.name(),
                        minecraftUuid, "Deprecated whitelist role migration")) {
                    throw new IllegalStateException("Deprecated migration application was already decided");
                }
                broadcasts.broadcast(new WhitelistEntry(profile.uuid(), profile.name(), true));
                event.getGuild().addRoleToMember(event.getMember(), event.getGuild().getRoleById(config.whitelistRoleId()))
                        .reason("Deprecated whitelist migration")
                        .queue();
                DiscordBot.removeDeprecatedWhitelistRole(
                        config, event.getGuild(), event.getMember(), "Deprecated whitelist migration approved");
            } else if (DiscordBot.isConfigured(config.applicationsChannelId())) {
                TextChannel applicationsChannel = event.getJDA().getTextChannelById(config.applicationsChannelId());
                if (applicationsChannel != null) {
                    EmbedBuilder embed = new EmbedBuilder()
                            .setTitle("Minecraft whitelist application")
                            .addField("Discord", event.getUser().getAsMention(), true)
                            .addField("Minecraft", profile.name(), true)
                            .addField("UUID", profile.uuid(), false)
                            .setFooter("Application " + applicationId);
                    applicationsChannel.sendMessageEmbeds(embed.build())
                            .setActionRow(applicationVoteButtons(applicationId, 0, 0, false)
                                    .toArray(Button[]::new))
                            .queue(message -> {
                                try {
                                    applications.setApplicationPostMessage(
                                            applicationId, applicationsChannel.getId(), message.getId());
                                    if (applications.getVoteSummary(applicationId) == null) {
                                        disableApplicationButtons(message);
                                    }
                                } catch (SQLException error) {
                                    LOG.error("Could not save application post for {}", applicationId, error);
                                }
                            });
                }
            }
            event.getHook().sendMessage(autoApproveDeprecated
                            ? "Your existing whitelist migration was approved."
                            : "Application submitted successfully.")
                    .setEphemeral(true)
                    .queue();
        } catch (Exception error) {
            LOG.error("Could not submit Minecraft application", error);
            event.getHook().sendMessage("Application submission failed.").setEphemeral(true).queue();
        }
    }

    private void handleApplicationVote(ButtonInteractionEvent event) {
        if (!DiscordBot.hasRole(event.getMember(), config.adminRoleId(), config.moderatorRoleId())) {
            event.reply("Only admins and moderators can vote.").setEphemeral(true).queue();
            return;
        }

        String componentId = event.getComponentId();
        String applicationIdText = componentId.substring(componentId.indexOf(':') + 1);
        UUID applicationId = UUID.fromString(applicationIdText);
        boolean approved = componentId.startsWith("application_approve:");

        try {
            applications.setVote(applicationId, event.getUser().getId(), approved);
            ApplicationRepository.VoteSummary summary = applications.getVoteSummary(applicationId);
            if (summary == null) {
                disableApplicationButtons(event.getMessage());
                event.reply("This application is already decided.").setEphemeral(true).queue();
                return;
            }

            java.util.Set<String> staffIds = new java.util.HashSet<>();
            for (Member member : event.getGuild().getMembers()) {
                boolean staff = DiscordBot.hasRole(member, config.adminRoleId(), config.moderatorRoleId());
                if (staff) {
                    staffIds.add(member.getId());
                }
            }

            int approvalCount = 0;
            int rejectionCount = 0;
            for (var vote : summary.votes().entrySet()) {
                if (!staffIds.contains(vote.getKey())) {
                    continue;
                }
                if ("approve".equals(vote.getValue())) {
                    approvalCount++;
                } else if ("reject".equals(vote.getValue())) {
                    rejectionCount++;
                }
            }

            int required = ApplicationPolicy.requiredApprovals(staffIds.size());
            Member applicant = event.getGuild().getMemberById(summary.discordUserId());
            boolean approvalThresholdReached = ApplicationPolicy.isApproved(
                    approvalCount, staffIds.size());
            boolean eligibleForApproval = ApplicationPolicy.isApproved(
                    approvalCount, staffIds.size(), applicant != null);
            if (approvalThresholdReached && !eligibleForApproval) {
                applications.closeOpenApplications(summary.discordUserId());
                disableApplicationButtons(event.getMessage());
                event.reply("Cannot approve an application from someone who is no longer in the server.")
                        .setEphemeral(true)
                        .queue();
                return;
            }
            if (eligibleForApproval) {
                if (!applications.approve(applicationId, summary.discordUserId(), summary.minecraftName(),
                        summary.minecraftUuid(),
                        "Approved by " + approvalCount + " of " + staffIds.size() + " staff")) {
                    disableApplicationButtons(event.getMessage());
                    event.reply("This application is already decided.").setEphemeral(true).queue();
                    return;
                }
                updateApplicationButtons(event.getMessage(), applicationId,
                        approvalCount, rejectionCount, true);
                broadcasts.broadcast(new WhitelistEntry(
                        summary.minecraftUuid().toString(), summary.minecraftName(), true));
                var whitelistRole = event.getGuild().getRoleById(config.whitelistRoleId());
                if (applicant != null && whitelistRole != null) {
                    event.getGuild().addRoleToMember(applicant, whitelistRole)
                            .reason("Minecraft application approved")
                            .queue();
                }
                if (applicant != null) {
                    DiscordBot.removeDeprecatedWhitelistRole(
                            config, event.getGuild(), applicant, "Minecraft application approved");
                }
                event.reply("Application approved and Minecraft whitelist link created.")
                        .setEphemeral(true)
                        .queue();
            } else if (ApplicationPolicy.impossible(approvalCount, rejectionCount, staffIds.size())) {
                if (!applications.reject(applicationId,
                        "Application could no longer reach 70% approval")) {
                    disableApplicationButtons(event.getMessage());
                    event.reply("This application is already decided.").setEphemeral(true).queue();
                    return;
                }
                updateApplicationButtons(event.getMessage(), applicationId,
                        approvalCount, rejectionCount, true);
                event.getGuild().ban(net.dv8tion.jda.api.entities.UserSnowflake.fromId(summary.discordUserId()), 0, TimeUnit.SECONDS)
                        .reason("Minecraft application could no longer reach 70% approval")
                        .queue();
                event.reply("Application rejected: 70% approval can no longer be reached.")
                        .setEphemeral(true)
                        .queue();
            } else {
                updateApplicationButtons(event.getMessage(), applicationId,
                        approvalCount, rejectionCount, false);
                event.reply("Vote recorded: " + approvalCount + " approvals, " + required
                                + " required.")
                        .setEphemeral(true)
                        .queue();
            }
        } catch (Exception error) {
            LOG.error("Could not process application vote", error);
            event.reply("Vote processing failed.").setEphemeral(true).queue();
        }
    }

    static List<Button> applicationVoteButtons(UUID applicationId, int approvalCount,
                                               int rejectionCount, boolean disabled) {
        Button approve = Button.success("application_approve:" + applicationId,
                "Approve (" + approvalCount + ")");
        Button reject = Button.danger("application_reject:" + applicationId,
                "Reject (" + rejectionCount + ")");
        return disabled
                ? List.of(approve.asDisabled(), reject.asDisabled())
                : List.of(approve, reject);
    }

    private void updateApplicationButtons(Message message, UUID applicationId, int approvalCount,
                                          int rejectionCount, boolean disabled) {
        message.editMessageComponents(ActionRow.of(applicationVoteButtons(
                        applicationId, approvalCount, rejectionCount, disabled)))
                .queue(null, error -> LOG.warn("Could not update vote buttons for application {}", applicationId, error));
    }

    private void disableApplicationButtons(Message message) {
        List<Button> disabledButtons = message.getButtons().stream().map(Button::asDisabled).toList();
        if (!disabledButtons.isEmpty()) {
            message.editMessageComponents(ActionRow.of(disabledButtons))
                    .queue(null, error -> LOG.warn("Could not disable application buttons on message {}",
                            message.getId(), error));
        }
    }

    void expireUndecidedApplications(net.dv8tion.jda.api.JDA jda) throws SQLException {
        for (ApplicationRepository.ApplicationPost post : applications.expireUndecidedApplications()) {
            TextChannel channel = jda.getTextChannelById(post.channelId());
            if (channel == null) {
                LOG.warn("Application channel {} for expired application {} was not found",
                        post.channelId(), post.applicationId());
                continue;
            }
            channel.retrieveMessageById(post.messageId()).queue(
                    this::disableApplicationButtons,
                    error -> LOG.warn("Could not retrieve expired application post {}",
                            post.messageId(), error)
            );
        }
    }

}
