package com.whitelistmanager.bot;

import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleAddEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleRemoveEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberUpdateEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.EmbedBuilder;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

public final class DiscordBot extends ListenerAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(DiscordBot.class);
    private static final String CONNECTED_CHAT_EMOJI = "\uD83C\uDFAE";

    private final BotConfig config;
    private final Database database;
    private final ApplicationRepository applications;
    private final InstanceRepository instances;
    private final MinecraftProfileResolver profiles;

    public DiscordBot(BotConfig config, Database database) {
        this.config = config;
        this.database = database;
        this.applications = new ApplicationRepository(database);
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
                        .addOption(OptionType.STRING, "modpack", "Modpack name", true)
        ).queue();

        if (config.entryChannelId() == null || config.entryChannelId().isBlank()) {
            LOG.warn("APPLICATION_ENTRY_CHANNEL_ID is not configured");
            return;
        }

        TextChannel entry = event.getJDA().getTextChannelById(config.entryChannelId());
        if (entry == null) {
            LOG.error("Configured entry channel {} was not found", config.entryChannelId());
            return;
        }

        purgeEntryChannel(entry);
        entry.sendMessage(config.welcomeMessage()).queue();
        entry.sendMessage(config.rulesMessage()).queue();
        entry.sendMessage("Post an application to join the Minecraft servers.")
                .setActionRow(Button.primary("minecraft_apply", "Apply"))
                .queue();
        entry.sendMessage("React with " + CONNECTED_CHAT_EMOJI + " to join the connected game chat.")
                .queue(message -> message.addReaction(Emoji.fromUnicode(CONNECTED_CHAT_EMOJI)).queue());
    }

    private void purgeEntryChannel(TextChannel entry) {
        entry.getHistory().retrievePast(100).queue(messages -> {
            for (Message message : messages) {
                message.delete().reason("Protected entry channel startup purge").queue(
                        null,
                        error -> LOG.debug("Could not purge entry message {}", message.getId())
                );
            }
        });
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
        event.getGuild().ban(event.getAuthor(), 0, TimeUnit.SECONDS)
                .reason("Posted a message in the protected entry channel")
                .queue(
                        null,
                        error -> LOG.debug("Skipped entry-channel ban for {}: {}", event.getAuthor().getId(), error.getMessage())
                );
    }

    @Override
    public void onMessageReactionAdd(@NotNull MessageReactionAddEvent event) {
        if (!isConnectedChatReaction(event)) {
            return;
        }
        setConnectedChatRole(event.getMember(), true);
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
                && event.getReaction().getEmoji().getName().equals(CONNECTED_CHAT_EMOJI);
    }

    private boolean isConnectedChatReaction(MessageReactionRemoveEvent event) {
        return config.connectedChatRoleId() != null
                && !config.connectedChatRoleId().isBlank()
                && event.getReaction().getEmoji().getName().equals(CONNECTED_CHAT_EMOJI);
    }

    private void setConnectedChatRole(Member member, boolean enabled) {
        if (member == null) {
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

            boolean deprecated = event.getMember() != null
                    && event.getMember().getRoles().stream()
                    .anyMatch(role -> role.getId().equals(config.deprecatedWhitelistRoleId()));
            UUID applicationId = applications.submit(
                    event.getUser().getId(),
                    profile.name(),
                    UUID.fromString(profile.uuid()),
                    "{}",
                    deprecated
            );
            if (deprecated) {
                applications.approve(applicationId, event.getUser().getId(), profile.name(),
                        UUID.fromString(profile.uuid()), "Deprecated whitelist role migration");
                event.getGuild().addRoleToMember(event.getMember(), event.getGuild().getRoleById(config.whitelistRoleId()))
                        .reason("Deprecated whitelist migration")
                        .queue();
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
                            .setActionRow(
                                    Button.success("application_approve:" + applicationId, "Approve"),
                                    Button.danger("application_reject:" + applicationId, "Reject")
                            )
                            .queue();
                }
            }
            event.getHook().sendMessage(deprecated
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
                applications.approve(applicationId, summary.discordUserId(), summary.minecraftName(),
                        summary.minecraftUuid(), "Approved by " + approvalCount + " of " + staffIds.size() + " staff");
                Member applicant = event.getGuild().getMemberById(summary.discordUserId());
                var whitelistRole = event.getGuild().getRoleById(config.whitelistRoleId());
                if (applicant != null && whitelistRole != null) {
                    event.getGuild().addRoleToMember(applicant, whitelistRole)
                            .reason("Minecraft application approved")
                            .queue();
                }
                event.reply("Application approved and Minecraft whitelist link created.")
                        .setEphemeral(true)
                        .queue();
            } else if (ApplicationPolicy.impossible(approvalCount, rejectionCount, staffIds.size())) {
                event.getGuild().ban(net.dv8tion.jda.api.entities.UserSnowflake.fromId(summary.discordUserId()), 0, TimeUnit.SECONDS)
                        .reason("Minecraft application could no longer reach 70% approval")
                        .queue();
                event.reply("Application rejected: 70% approval can no longer be reached.")
                        .setEphemeral(true)
                        .queue();
            } else {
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

    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        if (!event.getName().equals("instance-create")) {
            return;
        }
        if (event.getMember() == null
                || event.getMember().getRoles().stream()
                .noneMatch(role -> role.getId().equals(config.adminRoleId()))) {
            event.reply("Only admins can register instances.").setEphemeral(true).queue();
            return;
        }
        try {
            String ip = event.getOption("ip").getAsString();
            int port = event.getOption("port").getAsInt();
            String name = event.getOption("name").getAsString();
            String modpack = event.getOption("modpack").getAsString();
            InstanceRepository.CreatedInstance instance = instances.create(name, ip, port, modpack);

            var guild = event.getGuild();
            var category = guild.createCategory(name).complete();
            var general = category.createTextChannel("general").complete();
            var info = category.createTextChannel("info").complete();
            var connected = category.createTextChannel("connected-chat").complete();
            info.sendMessage("Server: " + ip + ":" + port).queue();
            instances.updateDiscordChannels(instance.id(), category.getId(), general.getId(),
                    info.getId(), connected.getId());

            event.reply("Instance created. Configure the mod with this token: `" + instance.token() + "`")
                    .setEphemeral(true)
                    .queue();
        } catch (Exception error) {
            LOG.error("Could not create Minecraft instance", error);
            event.reply("Instance creation failed.").setEphemeral(true).queue();
        }
    }

    @Override
    public void onGuildMemberJoin(@NotNull GuildMemberJoinEvent event) {
        updateMemberState(event.getMember().getId(), "active");
    }

    @Override
    public void onGuildMemberRemove(@NotNull GuildMemberRemoveEvent event) {
        updateMemberState(event.getUser().getId(), "inactive");
    }

    @Override
    public void onGuildMemberUpdate(@NotNull GuildMemberUpdateEvent event) {
        if (event.getMember().getRoles().stream()
                .anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            updateMemberState(event.getMember().getId(), "active");
        }
    }

    @Override
    public void onGuildMemberRoleAdd(@NotNull GuildMemberRoleAddEvent event) {
        if (event.getRoles().stream().anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            updateMemberState(event.getMember().getId(), "active");
        }
    }

    @Override
    public void onGuildMemberRoleRemove(@NotNull GuildMemberRoleRemoveEvent event) {
        if (event.getRoles().stream().anyMatch(role -> role.getId().equals(config.whitelistRoleId()))) {
            updateMemberState(event.getMember().getId(), "inactive");
        }
    }

    private void updateMemberState(String discordUserId, String state) {
        try (java.sql.Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO discord_members(discord_user_id, whitelist_state, joined_at, left_at, updated_at)
                     VALUES (?, ?, CASE WHEN ? = 'active' THEN NOW() ELSE NULL END,
                             CASE WHEN ? = 'inactive' THEN NOW() ELSE NULL END, NOW())
                     ON CONFLICT(discord_user_id) DO UPDATE SET
                         whitelist_state = EXCLUDED.whitelist_state,
                         joined_at = CASE WHEN EXCLUDED.whitelist_state = 'active' THEN NOW() ELSE discord_members.joined_at END,
                         left_at = CASE WHEN EXCLUDED.whitelist_state = 'inactive' THEN NOW() ELSE discord_members.left_at END,
                         updated_at = NOW()
                     """)) {
            statement.setString(1, discordUserId);
            statement.setString(2, state);
            statement.setString(3, state);
            statement.setString(4, state);
            statement.executeUpdate();
        } catch (SQLException error) {
            LOG.error("Could not update Discord member state", error);
        }
    }
}
