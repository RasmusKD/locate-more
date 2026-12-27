package com.rasmus.locatemore;

import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.world.level.biome.Climate;

/**
 * Tells that no target biome is at a sample without searching the biome tree:
 * one non-target point that is strictly nearer to the sample than every target
 * point is enough, because the nearest point wins. The point to try is the one
 * that won at the previous sample of the same height, which on a map of
 * contiguous biomes usually still beats the targets. The comparison is
 * vanilla's own fitness on vanilla's own quantized values, so a yes is exact;
 * a no only means that the tree has to be searched.
 *
 * <p>One instance belongs to one thread; {@link Points} is shared.
 */
final class RivalCheck<B> {

    /** Longs per point: squared offset, then core min, core max and extra cost for each dimension (ClimateMetric). */
    private static final int STRIDE = 1 + 6 * 3;

    /** A parameter list flattened per biome, with the target points on their own. */
    static final class Points<B> {
        private final Map<B, long[]> byBiome = new HashMap<>();
        private final long[] targets;

        Points(List<? extends Pair<Climate.ParameterPoint, B>> points, Predicate<? super B> isTarget) {
            Map<B, List<Climate.ParameterPoint>> grouped = new HashMap<>();
            List<Climate.ParameterPoint> targetPoints = new ArrayList<>();
            for (Pair<Climate.ParameterPoint, B> pair : points) {
                if (isTarget.test(pair.getSecond())) {
                    targetPoints.add(pair.getFirst());
                } else {
                    grouped.computeIfAbsent(pair.getSecond(), biome -> new ArrayList<>()).add(pair.getFirst());
                }
            }
            grouped.forEach((biome, list) -> byBiome.put(biome, flatten(list)));
            targets = flatten(targetPoints);
        }

        private static long[] flatten(List<Climate.ParameterPoint> points) {
            long[] out = new long[points.size() * STRIDE];
            int at = 0;
            for (Climate.ParameterPoint point : points) {
                out[at++] = ClimateMetric.offsetSquared(point);
                for (int dim = 0; dim < 6; dim++) {
                    Climate.Parameter parameter = ProvenRejection.parameter(point, dim);
                    out[at++] = ClimateMetric.min(parameter);
                    out[at++] = ClimateMetric.max(parameter);
                    out[at++] = ClimateMetric.extra(parameter);
                }
            }
            return out;
        }
    }

    private final Points<B> points;
    private final long[][] rivalPoints;
    private final int[] rivalAt;

    /** @param slots how many separate last winners to remember */
    RivalCheck(Points<B> points, int slots) {
        this.points = points;
        this.rivalPoints = new long[slots][];
        this.rivalAt = new int[slots];
    }

    /** True when the remembered point of this slot is strictly nearer to the sample than every target point. */
    boolean beatsTargets(int slot, long[] sample) {
        long[] rival = rivalPoints[slot];
        if (rival == null) {
            return false;
        }
        long limit = fitness(rival, rivalAt[slot], sample, Long.MAX_VALUE);
        long[] targets = points.targets;
        for (int at = 0; at < targets.length; at += STRIDE) {
            if (fitness(targets, at, sample, limit) <= limit) {
                return false;
            }
        }
        return true;
    }

    /** Remembers the winner's nearest point; a target biome is not remembered. */
    void remember(int slot, B winner, long[] sample) {
        long[] own = points.byBiome.get(winner);
        if (own == null) {
            return;
        }
        long best = Long.MAX_VALUE;
        for (int at = 0; at < own.length; at += STRIDE) {
            long fitness = fitness(own, at, sample, best);
            if (fitness < best) {
                best = fitness;
                rivalPoints[slot] = own;
                rivalAt[slot] = at;
            }
        }
    }

    /** Vanilla's fitness; once it exceeds {@code limit}, any value above the limit. */
    private static long fitness(long[] points, int at, long[] sample, long limit) {
        long sum = points[at];
        int p = at + 1;
        for (int dim = 0; dim < 6 && sum <= limit; dim++, p += 3) {
            long value = sample[dim];
            long distance = value < points[p] ? points[p] - value : Math.max(value - points[p + 1], 0);
            distance += points[p + 2];
            sum += distance * distance;
        }
        return sum;
    }
}
