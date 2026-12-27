package com.rasmus.locatemore;

import net.minecraft.world.level.biome.Climate;

/**
 * How this Minecraft line measures the distance from a value to a parameter's
 * interval, in the one form the rejection proofs work with: the distance to a
 * closed interval of quantized values (the core) plus a constant.
 * Up to 26.3 the declared interval is closed and is its own core.
 */
final class ClimateMetric {
    private ClimateMetric() {
    }

    static long min(Climate.Parameter parameter) {
        return parameter.min();
    }

    static long max(Climate.Parameter parameter) {
        return parameter.max();
    }

    /** What the parameter costs even at a value inside its core. */
    static long extra(Climate.Parameter parameter) {
        return 0;
    }

    /** What the point's offset adds to its fitness. */
    static long offsetSquared(Climate.ParameterPoint point) {
        long offset = point.offset();
        return offset * offset;
    }
}
