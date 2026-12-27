package com.rasmus.locatemore;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.world.level.biome.Climate;
import org.junit.jupiter.api.Test;

/**
 * The remembered rival against vanilla's own biome tree: wherever the check
 * says that no target is there, the tree must not return a target. The lists
 * are small and coarse on purpose, so ties, points without width and samples
 * on interval ends are common.
 */
class RivalCheckTest {

    @Test
    void neverRejectsWhatTheTreeReturns() {
        Random random = new Random(20260821);
        int rejected = 0;
        for (int round = 0; round < 300; round++) {
            List<Pair<Climate.ParameterPoint, String>> list = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                list.add(Pair.of(new Climate.ParameterPoint(interval(random), interval(random), interval(random),
                        interval(random), interval(random), interval(random), random.nextInt(4)), "b" + i % 5));
            }
            Climate.ParameterList<String> tree = new Climate.ParameterList<>(list);
            var points = new RivalCheck.Points<>(list, "b0"::equals);
            var rivals = new RivalCheck<>(points, 1);
            for (int n = 0; n < 400; n++) {
                long[] s = new long[6];
                for (int d = 0; d < 6; d++) {
                    s[d] = random.nextInt(13) - 6;
                }
                boolean beaten = rivals.beatsTargets(0, s);
                String found = tree.findValue(new Climate.TargetPoint(s[0], s[1], s[2], s[3], s[5], s[4]));
                if (beaten) {
                    rejected++;
                    assertFalse(found.equals("b0"), "rejected a sample where the tree returns the target");
                }
                rivals.remember(0, found, s);
            }
        }
        assertTrue(rejected > 10_000, "the check hardly ever applied: " + rejected);
    }

    private static Climate.Parameter interval(Random random) {
        int a = random.nextInt(9) - 4;
        return new Climate.Parameter(a, a + random.nextInt(3));
    }
}
