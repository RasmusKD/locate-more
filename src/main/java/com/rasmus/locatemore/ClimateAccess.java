package com.rasmus.locatemore;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * The one place the biome engine touches the climate sampler stack. Minecraft
 * 26.3 rewrote it (compiled float samplers instead of double density
 * functions), so the 26.3 jar replaces this file; everything else in the
 * engine talks to this narrow surface. Dimensions are 0 temperature,
 * 1 humidity, 2 continentalness, 3 erosion, 4 weirdness (the five 2D ones),
 * 5 depth. Safe to share across threads, like the sampler stack it wraps.
 */
final class ClimateAccess {
    private final Climate.Sampler sampler;

    private ClimateAccess(Climate.Sampler sampler) {
        this.sampler = sampler;
    }

    static ClimateAccess of(ServerLevel level) {
        return new ClimateAccess(level.getChunkSource().randomState().sampler());
    }

    /** The same lookup vanilla's chunk generation does for one quart position. */
    Holder<Biome> biome(BiomeSource source, int quartX, int quartY, int quartZ) {
        return source.getNoiseBiome(quartX, quartY, quartZ, sampler);
    }

    /** One of the five 2D climate values at a block position, as a float like the target point. */
    float flat(int dim, int blockX, int blockY, int blockZ) {
        return (float) function(dim).compute(new DensityFunction.SinglePointContext(blockX, blockY, blockZ));
    }

    float depth(int blockX, int blockY, int blockZ) {
        return flat(5, blockX, blockY, blockZ);
    }

    /**
     * A view for ONE thread that computes shared sub-noises once per position.
     * The plain sampler evaluates the coordinate shift again for each of the
     * five flat noises, and continentalness, erosion and weirdness again inside
     * depth for every y. Here each of those nodes remembers its last value, so
     * a column costs one evaluation of each noise. The nodes themselves are
     * vanilla's own, so the values are bit-identical.
     *
     * @param columnConstant the caller has established that the five flat values
     *                       do not depend on y, so they are remembered per column
     *                       instead of per position
     */
    ClimateAccess cursor(boolean columnConstant) {
        Memoizer memoizer = new Memoizer(columnConstant);
        // Before depth, which contains the ridge noise that weirdness is.
        DensityFunction weirdness = memoizer.root(sampler.weirdness());
        return new ClimateAccess(new Climate.Sampler(
                memoizer.root(sampler.temperature()),
                memoizer.root(sampler.humidity()),
                memoizer.root(sampler.continentalness()),
                memoizer.root(sampler.erosion()),
                memoizer.root(sampler.depth(), false),
                weirdness,
                sampler.spawnTarget()));
    }

    /** Replaces the shift noises and the flat climate functions, wherever they occur, by remembering nodes. */
    private static final class Memoizer implements DensityFunction.Visitor {
        private final boolean columnConstant;
        private final Map<DensityFunction, DensityFunction> memos = new HashMap<>();

        Memoizer(boolean columnConstant) {
            this.columnConstant = columnConstant;
        }

        DensityFunction root(DensityFunction function) {
            return root(function, columnConstant);
        }

        DensityFunction root(DensityFunction function, boolean anyY) {
            DensityFunction mapped = function.mapAll(this);
            return mapped instanceof Memo ? mapped : memos.computeIfAbsent(mapped, f -> new Memo(f, anyY));
        }

        @Override
        public DensityFunction apply(DensityFunction function) {
            DensityFunction known = memos.get(function);
            if (known != null) {
                return known;
            }
            // Both sample their noise with the y term fixed at 0.
            String name = function.getClass().getSimpleName();
            if (name.equals("ShiftA") || name.equals("ShiftB")) {
                Memo memo = new Memo(function, true);
                memos.put(function, memo);
                return memo;
            }
            return function;
        }
    }

    /** Last value of a function; not thread-safe. */
    private static final class Memo implements DensityFunction.SimpleFunction {
        private final DensityFunction function;
        private final boolean anyY;
        private boolean filled;
        private int x;
        private int y;
        private int z;
        private double value;

        Memo(DensityFunction function, boolean anyY) {
            this.function = function;
            this.anyY = anyY;
        }

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            int blockX = context.blockX();
            int blockY = context.blockY();
            int blockZ = context.blockZ();
            if (!filled || x != blockX || z != blockZ || (!anyY && y != blockY)) {
                value = function.compute(context);
                x = blockX;
                y = blockY;
                z = blockZ;
                filled = true;
            }
            return value;
        }

        @Override
        public double minValue() {
            return function.minValue();
        }

        @Override
        public double maxValue() {
            return function.maxValue();
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            throw new UnsupportedOperationException("sampling only");
        }
    }

    /** Provable lower bound of the dimension's values. */
    double min(int dim) {
        return function(dim).minValue();
    }

    /** Provable upper bound of the dimension's values. */
    double max(int dim) {
        return function(dim).maxValue();
    }

    private DensityFunction function(int dim) {
        return switch (dim) {
            case 0 -> sampler.temperature();
            case 1 -> sampler.humidity();
            case 2 -> sampler.continentalness();
            case 3 -> sampler.erosion();
            case 4 -> sampler.weirdness();
            default -> sampler.depth();
        };
    }
}
