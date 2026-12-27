package com.rasmus.locatemore;

import java.util.function.Predicate;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;

/**
 * Permission nodes with vanilla's gamemaster check as the fallback: with a
 * permissions mod (LuckPerms etc.) servers can hand out the subcommands
 * individually, e.g. track and compass to moderators without prune and verify.
 *
 * 26.4 only takes command predicates it can carry over to its parsing and
 * suggestion trees, so the check runs inside Fabric's own predicate. It asks
 * Fabric's permission event first and the older permissions API after it.
 */
final class Perms {

    private Perms() {
    }

    /** Passes when any of the nodes is granted. */
    static Predicate<CommandSourceStack> anyOf(String... nodes) {
        return PermissionPredicates.custom(context -> {
            for (String node : nodes) {
                if (check(context, node)) {
                    return true;
                }
            }
            return false;
        }, false);
    }

    private static boolean check(PermissionContext context, String node) {
        TriState fabric = context.checkPermission(Identifier.fromNamespaceAndPath("locatemore", node));
        if (fabric != TriState.DEFAULT) {
            return fabric == TriState.TRUE;
        }
        CommandSourceStack source = context.get(PermissionContext.COMMAND_SOURCE_STACK);
        if (source == null && context.get(PermissionContext.ENTITY) instanceof ServerPlayer player) {
            source = player.createCommandSourceStack();
        }
        return source == null
                ? context.permissionLevel().isEqualOrHigherThan(PermissionLevel.GAMEMASTERS)
                : me.lucko.fabric.api.permissions.v0.Permissions.check(source, "locatemore." + node,
                        PermissionLevel.GAMEMASTERS);
    }
}
