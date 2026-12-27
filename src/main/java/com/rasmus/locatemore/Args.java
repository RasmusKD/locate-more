package com.rasmus.locatemore;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.world.entity.Entity;

/**
 * The plain number and text argument types. Up to 26.3 these are Brigadier's own.
 */
public final class Args {

    private Args() {
    }

    public static ArgumentType<Integer> integer() {
        return IntegerArgumentType.integer();
    }

    public static ArgumentType<Integer> integer(int min, int max) {
        return IntegerArgumentType.integer(min, max);
    }

    /** One unquoted word. */
    public static ArgumentType<String> word() {
        return StringArgumentType.word();
    }

    /** A word or a quoted string. */
    public static ArgumentType<String> string() {
        return StringArgumentType.string();
    }

    /** The rest of the line. */
    public static ArgumentType<String> rest() {
        return StringArgumentType.greedyString();
    }

    /** Suggestions that depend on who is typing. */
    static SuggestionProvider<CommandSourceStack> suggesting(
            BiFunction<Entity, SuggestionsBuilder, CompletableFuture<Suggestions>> suggestions) {
        return (context, builder) -> suggestions.apply(context.getSource().getEntity(), builder);
    }
}
