package com.whitelistmanager.bot;

import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Set;

public final class DiscordBot extends ListenerAdapter {
    private final EntryChannelListener entryChannel;
    private final MembershipListener membership;

    public DiscordBot(EntryChannelListener entryChannel, MembershipListener membership) {
        this.entryChannel = entryChannel;
        this.membership = membership;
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

        entryChannel.updateConnectedChatPermissions(event);
        membership.reconcileWhitelistLinks(event);
        entryChannel.initializeEntryChannel(event);
    }

    static boolean hasAdminRole(Set<String> roleIds, String adminRoleId) {
        return isConfigured(adminRoleId) && roleIds.contains(adminRoleId);
    }

    static boolean hasRole(Member member, String... roleIds) {
        return member != null && member.getRoles().stream()
                .anyMatch(role -> java.util.Arrays.stream(roleIds)
                        .anyMatch(roleId -> isConfigured(roleId) && role.getId().equals(roleId)));
    }

    static boolean isConfigured(String setting) {
        return setting != null && !setting.isBlank();
    }

    static void removeDeprecatedWhitelistRole(BotConfig config, Guild guild, Member member, String reason) {
        String deprecatedRoleId = config.deprecatedWhitelistRoleId();
        if (!isConfigured(deprecatedRoleId)) {
            return;
        }
        var deprecatedRole = guild.getRoleById(deprecatedRoleId);
        if (deprecatedRole != null && hasRole(member, deprecatedRoleId)) {
            guild.removeRoleFromMember(member, deprecatedRole).reason(reason).queue();
        }
    }

    static List<Button> applicationVoteButtons(java.util.UUID applicationId, int approvalCount,
                                                int rejectionCount, boolean disabled) {
        return ApplicationVotingListener.applicationVoteButtons(
                applicationId, approvalCount, rejectionCount, disabled);
    }
}
