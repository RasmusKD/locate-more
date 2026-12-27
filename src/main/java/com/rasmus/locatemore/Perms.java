package com.rasmus.locatemore;

import java.util.function.Predicate;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.permissions.PermissionLevel;

/**
 * Permission nodes with vanilla's gamemaster check as the fallback: with a
 * permissions mod (LuckPerms etc.) servers can hand out the subcommands
 * individually, e.g. track and compass to moderators without prune and verify.
 */
final class Perms {

    private Perms() {
    }

    /** Passes when any of the nodes is granted. */
    static Predicate<CommandSourceStack> anyOf(String... nodes) {
        return source -> {
            for (String node : nodes) {
                if (me.lucko.fabric.api.permissions.v0.Permissions.check(source, "locatemore." + node,
                        PermissionLevel.GAMEMASTERS)) {
                    return true;
                }
            }
            return false;
        };
    }
}
