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
import java.util.stream.Collectors;

public final class DiscordBot extends ListenerAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(DiscordBot.class);
    private static final String CONNECTED_CHAT_EMOJI = "\uD83C\uDFAE";

    private final BotConfig config;
    private final Database database;
    private final ApplicationRepository applications;
    private final ModerationActionRepository moderationActions;
    private final InstanceRepository instances;
    private final MinecraftProfileResolver profiles;
    private volatile String connectedChatMessageId;
    private volatile InstanceWebSocketServer webSocketServer;

    public DiscordBot(BotConfig config, Database database) {
        this.config = config;
        this.database = database;
        this.applications = new ApplicationRepository(database);
        this.moderationActions = new ModerationActionRepository(database);
        this.instances = new InstanceRepository(database);
        this.profiles = new MinecraftProfileResolver();
    }

    @Override
    public void onReady(@NotNull ReadyEvent event) {
        event.getJDA().updateCommands().addCommands(
                Commands.slash("instance-create", "Register a Minecraft instance")
                        .addOption(OptionType.STRING, "ip", "Server IP", true)
                        .addOption(OptionType.INTEGER, "port", "Server port", true)
                        .addOption(OptionType.STRING, "name", "Instance name", true)
                        .addOption(OptionType.STRING, "modpack", "Modpack name", true),
                Commands.slash("instance-renew-token", "Replace an instance token")
                        .addOption(OptionType.STRING, "name", "Instance name", true)
        ).queue();

        updateConnectedChatPermissions(event);
        reconcileWhitelistLinks(event);

        if (config.entryChannelId() == null || config.entryChannelId().isBlank()) {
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

    private void updateConnectedChatPermissions(ReadyEvent event) {
        if (config.connectedChatRoleId() == null || config.connectedChatRoleId().isBlank()) {
            LOG.error("CONNECTED_CHAT_ROLE_ID is not configured; connected-chat channels were not updated");
            return;
        }
        if (config.whitelistRoleId() == null || config.whitelistRoleId().isBlank()) {
            LOG.error("WHITELIST_ROLE_ID is not configured; connected-chat channels were not updated");
            return;
        }

        try {
            for (String channelId : instances.getConnectedChannelIds()) {
                TextChannel channel = event.getJDA().getTextChannelById(channelId);
                if (channel == null) {
                    LOG.warn("Connected-chat channel {} was not found", channelId);
                    continue;
                }
                applyConnectedChatPermissions(channel);
            }
        } catch (SQLException error) {
            LOG.error("Could not load connected-chat channels for permission updates", error);
        }
    }

    private void applyConnectedChatPermissions(TextChannel channel) {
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

        List<Permission> channelPermissions = List.of(
                Permission.VIEW_CHANNEL,
                Permission.MESSAGE_SEND,
                Permission.MESSAGE_HISTORY
        );
        channel.upsertPermissionOverride(guild.getPublicRole())
                .setPermissions(List.of(), List.of(Permission.VIEW_CHANNEL))
                .queue(null, error -> LOG.error("Could not restrict connected-chat channel {} for everyone",
                        channel.getId(), error));
        channel.upsertPermissionOverride(whitelistRole)
                .setPermissions(List.of(), List.of(Permission.VIEW_CHANNEL))
                .queue(null, error -> LOG.error("Could not restrict connected-chat channel {} for whitelist role",
                        channel.getId(), error));
        channel.upsertPermissionOverride(connectedChatRole)
                .setPermissions(channelPermissions, List.of())
                .queue(null, error -> LOG.error("Could not grant connected-chat access to role {} in channel {}",
                        connectedChatRole.getId(), channel.getId(), error));
        channel.upsertPermissionOverride(guild.getSelfMember())
                .setPermissions(channelPermissions, List.of())
                .queue(null, error -> LOG.error("Could not grant the bot access to connected-chat channel {}",
                        channel.getId(), error));
    }

    @Override
    public void onMessageReceived(@NotNull MessageReceivedEvent event) {
        if (!event.isFromGuild()
                || event.getAuthor().isBot()
                || config.entryChannelId() == null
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
        if (member != null && member.getRoles().stream()
                .anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            setConnectedChatRole(member, true);
        }
    }

    @Override
    public void onMessageReactionRemove(@NotNull MessageReactionRemoveEvent event) {
        if (!isConnectedChatReaction(event)) {
            return;
        }
        Member member = event.getGuild().getMemberById(event.getUserId());
        setConnectedChatRole(member, false);
    }

    private boolean isConnectedChatReaction(MessageReactionAddEvent event) {
        return config.connectedChatRoleId() != null
                && !config.connectedChatRoleId().isBlank()
                && connectedChatMessageId != null
                && connectedChatMessageId.equals(event.getMessageId())
                && event.getReaction().getEmoji().getName().equals(CONNECTED_CHAT_EMOJI);
    }

    private boolean isConnectedChatReaction(MessageReactionRemoveEvent event) {
        return config.connectedChatRoleId() != null
                && !config.connectedChatRoleId().isBlank()
                && connectedChatMessageId != null
                && connectedChatMessageId.equals(event.getMessageId())
                && event.getReaction().getEmoji().getName().equals(CONNECTED_CHAT_EMOJI);
    }

    private void setConnectedChatRole(Member member, boolean enabled) {
        if (member == null || config.connectedChatRoleId() == null || config.connectedChatRoleId().isBlank()) {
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
                    && event.getMember().getRoles().stream()
                    .anyMatch(role -> role.getId().equals(config.deprecatedWhitelistRoleId()));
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
                broadcastWhitelistUpdate(new WhitelistEntry(profile.uuid(), profile.name(), true));
                event.getGuild().addRoleToMember(event.getMember(), event.getGuild().getRoleById(config.whitelistRoleId()))
                        .reason("Deprecated whitelist migration")
                        .queue();
                removeDeprecatedWhitelistRole(
                        event.getGuild(), event.getMember(), "Deprecated whitelist migration approved");
            } else if (config.applicationsChannelId() != null) {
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
        if (event.getMember() == null
                || event.getMember().getRoles().stream()
                .noneMatch(role -> role.getId().equals(config.adminRoleId())
                        || role.getId().equals(config.moderatorRoleId()))) {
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
                boolean staff = member.getRoles().stream().anyMatch(role ->
                        role.getId().equals(config.adminRoleId())
                                || role.getId().equals(config.moderatorRoleId()));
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
            if (ApplicationPolicy.isApproved(approvalCount, staffIds.size())) {
                if (!applications.approve(applicationId, summary.discordUserId(), summary.minecraftName(),
                        summary.minecraftUuid(),
                        "Approved by " + approvalCount + " of " + staffIds.size() + " staff")) {
                    disableApplicationButtons(event.getMessage());
                    event.reply("This application is already decided.").setEphemeral(true).queue();
                    return;
                }
                updateApplicationButtons(event.getMessage(), applicationId,
                        approvalCount, rejectionCount, true);
                broadcastWhitelistUpdate(new WhitelistEntry(
                        summary.minecraftUuid().toString(), summary.minecraftName(), true));
                Member applicant = event.getGuild().getMemberById(summary.discordUserId());
                var whitelistRole = event.getGuild().getRoleById(config.whitelistRoleId());
                if (applicant != null && whitelistRole != null) {
                    event.getGuild().addRoleToMember(applicant, whitelistRole)
                            .reason("Minecraft application approved")
                            .queue();
                }
                if (applicant != null) {
                    removeDeprecatedWhitelistRole(
                            event.getGuild(), applicant, "Minecraft application approved");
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

    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        if (event.getName().equals("instance-renew-token")) {
            handleInstanceTokenRenewal(event);
            return;
        }
        if (!event.getName().equals("instance-create")) {
            return;
        }
        if (!hasAdminRole(event.getMember())) {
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
            if (config.whitelistRoleId() == null || config.whitelistRoleId().isBlank()) {
                throw new IllegalStateException("WHITELIST_ROLE_ID must be configured for connected-chat permissions");
            }
            var whitelistRole = guild.getRoleById(config.whitelistRoleId());
            if (whitelistRole == null) {
                throw new IllegalStateException("Configured whitelist role was not found");
            }
            var connectedChatRole = guild.getRoleById(config.connectedChatRoleId());
            if (connectedChatRole == null) {
                throw new IllegalStateException("Configured connected chat role was not found");
            }

            InstanceRepository.CreatedInstance instance = instances.create(name, ip, port, modpack);
            var category = guild.createCategory(name).complete();
            var general = category.createTextChannel("general").complete();
            var info = category.createTextChannel("info").complete();
            var connected = category.createTextChannel("connected-chat")
                    .addPermissionOverride(guild.getPublicRole(), null, java.util.List.of(Permission.VIEW_CHANNEL))
                    .addPermissionOverride(whitelistRole, java.util.List.of(),
                            java.util.List.of(Permission.VIEW_CHANNEL))
                    .addPermissionOverride(connectedChatRole,
                            java.util.List.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY),
                            null)
                    .addPermissionOverride(guild.getSelfMember(),
                            java.util.List.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY),
                            null)
                    .complete();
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
        if (!hasAdminRole(event.getMember())) {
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

    void setWebSocketServer(InstanceWebSocketServer webSocketServer) {
        this.webSocketServer = webSocketServer;
    }

    private boolean hasAdminRole(Member member) {
        return member != null && hasAdminRole(
                member.getRoles().stream().map(role -> role.getId()).collect(Collectors.toSet()),
                config.adminRoleId()
        );
    }

    static boolean hasAdminRole(Set<String> roleIds, String adminRoleId) {
        return adminRoleId != null && !adminRoleId.isBlank() && roleIds.contains(adminRoleId);
    }

    @Override
    public void onGuildMemberJoin(@NotNull GuildMemberJoinEvent event) {
        try {
            String discordUserId = event.getMember().getId();
            boolean changed = applications.restoreWhitelistLinkOnJoin(discordUserId);
            var link = applications.getWhitelistLink(discordUserId).filter(WhitelistEntry::active);
            if (changed) {
                link.ifPresent(this::broadcastWhitelistUpdate);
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

    private void removeDeprecatedWhitelistRole(Guild guild, Member member, String reason) {
        String deprecatedRoleId = config.deprecatedWhitelistRoleId();
        if (deprecatedRoleId == null || deprecatedRoleId.isBlank()) {
            return;
        }
        var deprecatedRole = guild.getRoleById(deprecatedRoleId);
        if (deprecatedRole != null && member.getRoles().stream()
                .anyMatch(role -> role.getId().equals(deprecatedRoleId))) {
            guild.removeRoleFromMember(member, deprecatedRole).reason(reason).queue();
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
        if (event.getRoles().stream().anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            setWhitelistLinkRoleAdded(event.getMember().getId());
        }
    }

    @Override
    public void onGuildMemberRoleRemove(@NotNull GuildMemberRoleRemoveEvent event) {
        if (event.getRoles().stream().anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            setWhitelistLinkRevoked(event.getMember().getId());
            setConnectedChatRole(event.getMember(), false);
        }
    }

    private void setWhitelistLinkState(String discordUserId, boolean active) {
        try {
            if (applications.setWhitelistLinkActive(discordUserId, active)) {
                applications.getWhitelistLink(discordUserId)
                        .ifPresent(entry -> broadcastWhitelistUpdate(entry, active));
            }
        } catch (SQLException error) {
            LOG.error("Could not update whitelist link state for member {}", discordUserId, error);
        }
    }

    private void setWhitelistLinkRoleAdded(String discordUserId) {
        try {
            if (applications.restoreWhitelistLink(discordUserId)) {
                applications.getWhitelistLink(discordUserId)
                        .ifPresent(entry -> broadcastWhitelistUpdate(entry, true));
            }
        } catch (SQLException error) {
            LOG.error("Could not restore whitelist link for member {}", discordUserId, error);
        }
    }

    private void setWhitelistLinkRevoked(String discordUserId) {
        try {
            if (applications.revokeWhitelistLink(discordUserId)) {
                applications.getWhitelistLink(discordUserId)
                        .ifPresent(entry -> broadcastWhitelistUpdate(entry, false));
            }
        } catch (SQLException error) {
            LOG.error("Could not revoke whitelist link for member {}", discordUserId, error);
        }
    }

    private void reconcileWhitelistLinks(ReadyEvent event) {
        String guildId = config.discordGuildId();
        if (guildId == null || guildId.isBlank()) {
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
        if (config.whitelistRoleId() == null || config.whitelistRoleId().isBlank()) {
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
                        broadcastWhitelistUpdate(link.entry(), false);
                    }
                    continue;
                }

                boolean hasWhitelistRole = member.getRoles().stream()
                        .anyMatch(role -> role.getId().equals(config.whitelistRoleId()));
                boolean restoredOnRejoin = !hasWhitelistRole
                        && applications.restoreWhitelistLinkOnRejoin(
                                link.discordUserId(), member.getTimeJoined().toInstant());
                boolean changed = hasWhitelistRole
                        ? applications.restoreWhitelistLink(link.discordUserId())
                        : restoredOnRejoin || applications.revokeWhitelistLink(link.discordUserId());
                if (changed) {
                    applications.getWhitelistLink(link.discordUserId())
                            .ifPresent(entry -> broadcastWhitelistUpdate(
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

    private void broadcastWhitelistUpdate(WhitelistEntry entry) {
        broadcastWhitelistUpdate(entry, true);
    }

    private void broadcastWhitelistUpdate(WhitelistEntry entry, boolean active) {
        InstanceWebSocketServer current = webSocketServer;
        if (current != null) {
            current.broadcastWhitelistUpdate(
                    active ? "whitelist_add" : "whitelist_remove",
                    new WhitelistEntry(entry.minecraftUuid(), entry.minecraftName(), active)
            );
        }
    }
}
