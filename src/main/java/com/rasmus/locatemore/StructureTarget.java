package com.rasmus.locatemore;

import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.levelgen.structure.Structure;

/**
 * The structure or #tag a command names. Up to 26.3 the argument
 * carries only the name, so an unknown one is found out here.
 *
 * @param printable the name the way vanilla prints it
 * @param holders   null when the name resolves to nothing
 */
public record StructureTarget(String printable, HolderSet<Structure> holders) {

    private static final DynamicCommandExceptionType ERROR_INVALID = new DynamicCommandExceptionType(
            id -> Component.translatableEscape("commands.locate.structure.invalid", id));

    /** An argument node with vanilla's own structure argument type. */
    static RequiredArgumentBuilder<CommandSourceStack, ?> node(String name) {
        return RequiredArgumentBuilder.argument(name, ResourceOrTagKeyArgument.resourceOrTagKey(Registries.STRUCTURE));
    }

    static StructureTarget get(CommandContext<CommandSourceStack> ctx, String name) throws CommandSyntaxException {
        return of(ctx.getSource(), ResourceOrTagKeyArgument.getResourceOrTagKey(
                ctx, name, Registries.STRUCTURE, ERROR_INVALID));
    }

    public static StructureTarget of(CommandSourceStack source, ResourceOrTagKeyArgument.Result<Structure> result) {
        Registry<Structure> registry = source.getLevel().registryAccess().lookupOrThrow(Registries.STRUCTURE);
        return result.unwrap().map(
                key -> new StructureTarget(key.identifier().toString(),
                        registry.get(key).map(holder -> (HolderSet<Structure>) HolderSet.direct(holder)).orElse(null)),
                tag -> new StructureTarget("#" + tag.location(), registry.get(tag).orElse(null)));
    }

    HolderSet<Structure> resolve() throws CommandSyntaxException {
        if (holders == null) {
            throw ERROR_INVALID.create(printable);
        }
        return holders;
    }
}
