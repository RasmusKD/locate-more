package com.rasmus.locatemore;

import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.levelgen.structure.Structure;

/**
 * The structure or #tag a command names. From 26.4 the argument
 * itself resolves it, so an unknown name never gets this far.
 *
 * @param printable the name the way vanilla prints it
 * @param holders   null when the name resolves to nothing
 */
public record StructureTarget(String printable, HolderSet<Structure> holders) {

    private static final DynamicCommandExceptionType ERROR_INVALID = new DynamicCommandExceptionType(
            id -> Component.translatableEscape("commands.locate.structure.invalid", id));

    /** An argument node with vanilla's own structure argument type. */
    static RequiredArgumentBuilder<CommandSourceStack, ?> node(String name) {
        return RequiredArgumentBuilder.argument(name, ResourceOrTagArgument.resourceOrTag(Registries.STRUCTURE));
    }

    static StructureTarget get(CommandContext<CommandSourceStack> ctx, String name) throws CommandSyntaxException {
        return of(ctx.getSource(), ResourceOrTagArgument.getResourceOrTag(ctx, name, Registries.STRUCTURE));
    }

    public static StructureTarget of(CommandSourceStack source, ResourceOrTagArgument.Result<Structure> result) {
        return new StructureTarget(result.asPrintable(),
                result.unwrap().map(holder -> HolderSet.direct(holder), tag -> tag));
    }

    HolderSet<Structure> resolve() throws CommandSyntaxException {
        if (holders == null) {
            throw ERROR_INVALID.create(printable);
        }
        return holders;
    }
}
