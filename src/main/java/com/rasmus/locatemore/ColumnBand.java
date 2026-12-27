package com.rasmus.locatemore;

import java.util.Arrays;

/**
 * The columns of a square grid whose squared distance to the center, in grid
 * steps, lies in [from, to). The index order is by x, then z, so neighbours in
 * the index are mostly neighbours on the map. {@link #order} is a sort key for
 * ascending distance; columns at the same distance come in the order a ring
 * walk meets them: smaller square ring first, then x, then z. Consecutive
 * bands therefore give every column of the grid exactly once and in one fixed
 * order, whatever the band sizes are.
 */
final class ColumnBand {
    private final long from;
    private final int minRing;
    private final int size;
    private final int[] xs;
    private final int[] zs;

    private static final int INDEX_BITS = 22;
    private static final int RING_BITS = 20;

    private ColumnBand(long from, int minRing, int size, int[] xs, int[] zs) {
        this.from = from;
        this.minRing = minRing;
        this.size = size;
        this.xs = xs;
        this.zs = zs;
    }

    static ColumnBand of(long from, long to) {
        // The largest distance in steps of any column of the band, and the
        // smallest square ring one can lie on (a corner is sqrt 2 away).
        int reach = (int) floorSqrt(to - 1);
        int minRing = (int) floorSqrt(from / 2);
        int[] xs = new int[1024];
        int[] zs = new int[1024];
        int size = 0;
        for (int x = -reach; x <= reach; x++) {
            long xx = (long) x * x;
            int outer = (int) floorSqrt(to - 1 - xx);
            // Smallest |z| that is not nearer than the band.
            int inner = xx >= from ? 0 : (int) floorSqrt(from - 1 - xx) + 1;
            for (int z = -outer; z <= outer; z++) {
                if (z > -inner && z < inner) {
                    z = inner;
                    if (z > outer) {
                        break;
                    }
                }
                if (size == xs.length) {
                    xs = Arrays.copyOf(xs, size * 2);
                    zs = Arrays.copyOf(zs, size * 2);
                }
                xs[size] = x;
                zs[size++] = z;
            }
        }
        if (size > 1 << INDEX_BITS || to - from > 1L << (63 - INDEX_BITS - RING_BITS)) {
            throw new IllegalArgumentException("band too wide: " + from + " to " + to);
        }
        return new ColumnBand(from, minRing, size, xs, zs);
    }

    int size() {
        return size;
    }

    int x(int index) {
        return xs[index];
    }

    int z(int index) {
        return zs[index];
    }

    /** Squared distance in grid steps. */
    long distSqr(int index) {
        return (long) xs[index] * xs[index] + (long) zs[index] * zs[index];
    }

    /** Sort key of a column: distance, then square ring, then index. */
    long order(int index) {
        long ring = Math.max(Math.abs(xs[index]), Math.abs(zs[index])) - minRing;
        return (distSqr(index) - from) << (INDEX_BITS + RING_BITS) | ring << INDEX_BITS | index;
    }

    /** The column a sort key belongs to. */
    static int index(long order) {
        return (int) (order & ((1 << INDEX_BITS) - 1));
    }

    private static long floorSqrt(long value) {
        long root = (long) Math.sqrt((double) value);
        while (root * root > value) {
            root--;
        }
        while ((root + 1) * (root + 1) <= value) {
            root++;
        }
        return root;
    }
}
