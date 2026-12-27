package com.rasmus.locatemore;

import net.minecraft.world.level.biome.Climate;

/**
 * How this Minecraft line measures the distance from a value to a parameter's
 * interval, in the one form the rejection proofs work with: the distance to a
 * closed interval of quantized values (the core) plus a constant.
 * From 26.4 the declared maximum is exclusive: a value there is already one
 * step outside. A parameter whose minimum equals its maximum therefore never
 * contains anything and costs at least one step everywhere, which is the
 * distance to the two values around that edge plus one.
 */
final class ClimateMetric {
    private ClimateMetric() {
    }

    static long min(Climate.Parameter parameter) {
        return parameter.min() == parameter.max() ? parameter.min() - 1 : parameter.min();
    }

    static long max(Climate.Parameter parameter) {
        return parameter.min() == parameter.max() ? parameter.max() : parameter.max() - 1;
    }

    /** What the parameter costs even at a value inside its core. */
    static long extra(Climate.Parameter parameter) {
        return parameter.min() == parameter.max() ? 1 : 0;
    }

    /** What the point's offset adds to its fitness; the biome tree measures the offset
     * like any other parameter whose minimum equals its maximum, so 0 costs one step. */
    static long offsetSquared(Climate.ParameterPoint point) {
        long offset = Math.max(point.offset(), 1);
        return offset * offset;
    }
}
