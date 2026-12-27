package com.rasmus.locatemore;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.world.entity.Entity;

/**
 * The plain number and text argument types. From 26.4 vanilla refuses Brigadier's own
 * types when it sends the command tree, so these are vanilla's.
 */
public final class Args {

    private Args() {
    }

    public static ArgumentType<Integer> integer() {
        return IntegerArgument.integer();
    }

    public static ArgumentType<Integer> integer(int min, int max) {
        return IntegerArgument.integer(min, max);
    }

    /** One unquoted word. */
    public static ArgumentType<String> word() {
        return StringArgument.word();
    }

    /** A word or a quoted string. */
    public static ArgumentType<String> string() {
        return StringArgument.string();
    }

    /** The rest of the line. */
    public static ArgumentType<String> rest() {
        return StringArgument.greedyString();
    }

    /** Suggestions that depend on who is typing. */
    static SuggestionProvider<CommandSourceStack> suggesting(
            BiFunction<Entity, SuggestionsBuilder, CompletableFuture<Suggestions>> suggestions) {
        return SuggestionProviders.serverOnly((server, context, builder) ->
                suggestions.apply(context.getSource().entity(), builder));
    }
}
