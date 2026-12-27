package com.rasmus.locatemore;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Prediction;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/** The 26.4 side of VersionCompat (see the 26.1 file for the contract). */
final class VersionCompat {
    /** Vanilla's level for /tp and /locate. */
    static final net.minecraft.server.permissions.PermissionCheck GAMEMASTERS = net.minecraft.commands.CommandPermissionLevels.LEVEL_GAMEMASTERS;

    private VersionCompat() {
    }

    /** An argument node with vanilla's own biome or #tag argument type. */
    static RequiredArgumentBuilder<CommandSourceStack, ?> biomeNode(String name, CommandBuildContext context) {
        return RequiredArgumentBuilder.argument(name, ResourceOrTagArgument.resourceOrTag(Registries.BIOME));
    }

    static StructureTemplateManager templateManager(ServerLevel level) {
        return level.getStructureTemplateManager();
    }

    /**
     * Built like vanilla's StructureCheck builds it: a caching climate sampler
     * of its own per context, so the context is single-threaded by construction.
     */
    static Structure.GenerationContext generationContext(RegistryAccess registryAccess,
            ChunkGenerator generator, BiomeSource biomeSource, RandomState randomState,
            StructureTemplateManager templateManager, long seed, ChunkPos pos,
            LevelHeightAccessor heightAccessor, HolderSet<Biome> biomes) {
        return new Structure.GenerationContext(registryAccess, generator, biomeSource,
                randomState.createClimateSampler(SamplerContext.builder().enableCaches().build()),
                randomState, templateManager, seed, pos, heightAccessor, biomes::contains);
    }

    /** The biome a generation context sees at a quart position. */
    static Holder<Biome> biomeAt(Structure.GenerationContext context, int quartX, int quartY, int quartZ) {
        return context.noiseBiomeResolver().getNoiseBiome(quartX, quartY, quartZ);
    }

    /** Null when the chunk has no start of this structure. */
    static StructureStart startForStructure(StructureManager manager, ChunkAccess chunk, Structure structure) {
        return manager.getStartForStructure(structure, chunk);
    }

    static ItemEntity dropFromPlayer(ServerPlayer player, ItemStack stack) {
        return player.drop(stack, false, Prediction.PREDICTED);
    }

    /** Vanilla ignores the starts of a stored chunk that has not got past its structure stage. */
    static boolean storedStartsCount(CompoundTag chunkTag) {
        return !chunkTag.<ChunkStatus>read("status", ChunkStatus.CODEC).orElse(ChunkStatus.EMPTY)
                .isOrBefore(ChunkStatus.STRUCTURE_STARTS);
    }
}
