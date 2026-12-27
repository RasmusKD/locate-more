package com.rasmus.locatemore;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class ColumnBandTest {

    /** The order the search defines: a square ring walk, stable-sorted by distance. */
    private static List<String> ringWalk(int radius) {
        List<long[]> columns = new ArrayList<>();
        for (int ring = 0; ring <= radius; ring++) {
            for (int x = -ring; x <= ring; x++) {
                for (int z = -ring; z <= ring; z++) {
                    if (Math.max(Math.abs(x), Math.abs(z)) == ring && x * x + z * z <= radius * radius) {
                        columns.add(new long[]{x, z, x * x + z * z});
                    }
                }
            }
        }
        columns.sort(Comparator.comparingLong(c -> c[2]));
        return columns.stream().map(Arrays::toString).toList();
    }

    @Test
    void bandsOfAnySizeGiveTheRingWalkSortedByDistance() {
        int radius = 90;
        List<String> expected = ringWalk(radius);
        for (int seed = 0; seed < 20; seed++) {
            Random random = new Random(seed);
            List<String> actual = new ArrayList<>();
            long end = radius * radius + 1;
            for (long from = 0; from < end; ) {
                long to = Math.min(end, from + 1 + random.nextInt(1 + seed * 100));
                ColumnBand band = ColumnBand.of(from, to);
                long[] order = new long[band.size()];
                for (int i = 0; i < order.length; i++) {
                    order[i] = band.order(i);
                }
                Arrays.sort(order);
                for (long key : order) {
                    int i = ColumnBand.index(key);
                    actual.add(Arrays.toString(new long[]{band.x(i), band.z(i), band.distSqr(i)}));
                }
                from = to;
            }
            assertEquals(expected, actual, "seed " + seed);
        }
    }

    @Test
    void aFarBandHoldsExactlyItsColumns() {
        long from = 900_000L * 900_000L;
        ColumnBand band = ColumnBand.of(from, from + 50);
        for (int i = 0; i < band.size(); i++) {
            long d = band.distSqr(i);
            assertEquals(true, d >= from && d < from + 50);
            assertEquals(i, ColumnBand.index(band.order(i)));
            assertEquals(d - from, band.order(i) >>> 42);
        }
    }
}
