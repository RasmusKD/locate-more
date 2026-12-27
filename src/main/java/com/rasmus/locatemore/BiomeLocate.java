package com.rasmus.locatemore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.BossEvent;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The biome sibling of the structure engine: /locate biome with an optional
 * count, off the server thread. Vanilla's findClosestBiome3d blocks a tick
 * while it walks a square spiral in 32-block steps and returns the first
 * match, which is only approximately nearest (a ring's corner is farther
 * than the next ring's edge). This walks the same sample grid in exact
 * distance order instead, one sorted distance band after the other
 * (ColumnBand), and streams the N nearest matches to chat.
 *
 * <p>Biomes are pure seed math through the climate sampler, so unlike the
 * structure engine there is no disk, no chunk loads and no draw to
 * replicate: every verdict is the same getNoiseBiome call generation would
 * make. Off-thread sampling is safe for the same reason the structure
 * engine's math pool is: the sampler stack is used concurrently by
 * vanilla's own worldgen workers, and this mod has sampled it from worker
 * threads since the shadow path shipped.
 *
 * <p>Multiple results only make sense as distinct places: one swamp would
 * otherwise fill the whole list, sampled every 32 blocks. A hit within
 * {@code biomeSeparationBlocks} of an already accepted hit is suppressed,
 * so N results are N patches (or distant shores of a very large one).
 */
public final class BiomeLocate {

    private static final Logger LOGGER = LoggerFactory.getLogger("locatemore-biome");

    /** Vanilla's own sample resolutions (blocks): keep parity, results land
     * on the same grid vanilla would report. */
    private static final int HORIZ_STEP = 32;
    private static final int VERT_STEP = 64;

    private static final Map<Object, Task> ACTIVE = new ConcurrentHashMap<>();
    private static ExecutorService worker;

    private BiomeLocate() {
    }

    /** Lab-harness hook, sibling of AsyncLocate.idle(). */
    public static boolean idle() {
        return ACTIVE.isEmpty();
    }

    public static void init() {
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            Task task = ACTIVE.get(handler.getPlayer().getUUID());
            if (task != null) {
                task.abort();
                ACTIVE.remove(handler.getPlayer().getUUID(), task);
            }
        });
        // Biome tags rebind on datapack reload; the snapshotted candidate
        // holders would go stale.
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resources, success) -> {
            for (Task task : ACTIVE.values()) {
                task.abort();
            }
            ACTIVE.clear();
            CLIMATE_TRUSTED.set(true);
            CERTIFIED_TRUSTED.set(true);
            PREFILTERS.clear();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (Task task : ACTIVE.values()) {
                task.abort();
            }
            ACTIVE.clear();
            CLIMATE_TRUSTED.set(true);
            CERTIFIED_TRUSTED.set(true);
            PREFILTERS.clear();
            if (worker != null) {
                worker.shutdownNow();
                worker = null;
            }
        });
    }

    /**
     * Session trust for the column-constant climate shortcut, revoked by the
     * standing referee on any disagreement (the SetDraw pattern). Reset on
     * datapack reload and server stop, since both can change the router.
     */
    private static final AtomicBoolean CLIMATE_TRUSTED = new AtomicBoolean(true);
    private static final AtomicBoolean CLIMATE_WARNED = new AtomicBoolean();
    /** Tripwire for the prefilter's proofs themselves; a contradiction is a
     * bug in this mod's math, so every interval shortcut shuts off. */
    private static final AtomicBoolean CERTIFIED_TRUSTED = new AtomicBoolean(true);

    /**
     * Prefilters by what they are a pure function of: the parameter list
     * (replaced, never mutated, so keyed by identity), the target set and the
     * sampler's bounds. Cleared on datapack reload and server stop.
     */
    private record PrefilterKey(Object parameters, Set<Holder<Biome>> candidates, List<Long> bounds) {
        @Override
        public boolean equals(Object other) {
            return other instanceof PrefilterKey key && key.parameters == parameters
                    && key.candidates.equals(candidates) && key.bounds.equals(bounds);
        }

        @Override
        public int hashCode() {
            return (System.identityHashCode(parameters) * 31 + candidates.hashCode()) * 31 + bounds.hashCode();
        }
    }

    private static final Map<PrefilterKey, Prefilter> PREFILTERS = new ConcurrentHashMap<>();

    private static PrefilterKey prefilterKey(MultiNoiseBiomeSource multiNoise, Set<Holder<Biome>> candidates,
            ClimateAccess sampler) {
        List<Long> bounds = new ArrayList<>(12);
        for (int dim = 0; dim < 6; dim++) {
            bounds.add(quantize(sampler.min(dim)));
            bounds.add(quantize(sampler.max(dim)));
        }
        return new PrefilterKey(((com.rasmus.locatemore.mixin.MultiNoiseBiomeSourceInvoker) multiNoise)
                .locatemore$parameters(), candidates, bounds);
    }

    /**
     * Sized to the shared active-search cap: biome searches are pure math
     * and finish in well under a second on the common path, so they get
     * their own small pool rather than competing with structure searches
     * for the chunk-capable workers.
     */
    private static synchronized ExecutorService workerExecutor() {
        if (worker == null || worker.isShutdown()) {
            java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
            worker = Executors.newFixedThreadPool(Config.maxActiveSearches(), r -> {
                Thread thread = new Thread(r, "LocateMore-Biome-" + n.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });
        }
        return worker;
    }

    /**
     * Entry for both routes: the grafted count argument and the vanilla
     * one-result executor taken async by the mixin (count 1). Everything
     * the worker needs is snapshotted here on the server thread.
     */
    public static int start(CommandSourceStack source, ResourceOrTagArgument.Result<Biome> target, int count) {
        return start(source, target, count, 0);
    }

    /**
     * Constellation front door: the ordinary engine from the source's own
     * position, but hits complete a future (on the server thread) instead
     * of going to chat. Results are a deterministic distance-ordered
     * prefix, so an escalating caller re-requests with a larger count and
     * skips the indexes it already probed; no exclusion plumbing needed.
     */
    static java.util.concurrent.CompletableFuture<List<BlockPos>> startForNear(
            CommandSourceStack source, String printable, Set<Holder<Biome>> candidates, int count) {
        ServerLevel level = source.getLevel();
        BiomeSource biomeSource = level.getChunkSource().getGenerator().getBiomeSource();
        BlockPos origin = BlockPos.containing(source.getPosition());
        int[] sampleYs = Mth.outFromOrigin(origin.getY(), level.getMinY() + 1, level.getMaxY() + 1, VERT_STEP)
                .toArray();
        ClimateAccess sampler = ClimateAccess.of(level);
        MultiNoiseBiomeSource multiNoise =
                biomeSource instanceof MultiNoiseBiomeSource mn
                        && columnConstantClimate(sampler, origin, level.getMinY() + 1, level.getMaxY())
                        ? mn : null;
        AtomicBoolean abortFlag = new AtomicBoolean();
        SearchSession session = new SearchSession(source.getServer(), level.dimension(), source,
                printable, abortFlag::get);
        Task task = new Task(source.getServer(), level.dimension(), session, abortFlag,
                new Object(), candidates, count, origin, sampleYs,
                biomeSource, sampler, multiNoise);
        java.util.concurrent.CompletableFuture<List<BlockPos>> sink =
                new java.util.concurrent.CompletableFuture<>();
        task.apiSink = sink;
        ACTIVE.put(task.key, task);
        workerExecutor().execute(task::run);
        return sink;
    }

    /**
     * Pure-math probe for the constellation command: the first target biome
     * column within radius of center, walking rings outward, or null. Plain
     * full climate samples only, no shortcut tiers, so per the iron rule no
     * referee is needed; every input is captured on the server thread by
     * the caller, so this runs on any thread, given a sampler of its own.
     */
    static BlockPos anyWithin(BiomeSource biomeSource, ClimateAccess sampler, int[] sampleYs,
            Set<Holder<Biome>> targets, BlockPos center, int radius) {
        long radiusSqr = (long) radius * radius;
        int maxRing = radius / HORIZ_STEP + 1;
        for (int ring = 0; ring <= maxRing; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                        continue;
                    }
                    long ox = (long) dx * HORIZ_STEP;
                    long oz = (long) dz * HORIZ_STEP;
                    if (ox * ox + oz * oz > radiusSqr) {
                        continue;
                    }
                    int x = center.getX() + (int) ox;
                    int z = center.getZ() + (int) oz;
                    int noiseX = QuartPos.fromBlock(x);
                    int noiseZ = QuartPos.fromBlock(z);
                    for (int y : sampleYs) {
                        Holder<Biome> biome = sampler.biome(biomeSource,
                                noiseX, QuartPos.fromBlock(y), noiseZ);
                        if (targets.contains(biome)) {
                            return new BlockPos(x, y, z);
                        }
                    }
                }
            }
        }
        return null;
    }

    public static int start(CommandSourceStack source, ResourceOrTagArgument.Result<Biome> target,
            int count, int minDistanceBlocks) {
        ServerLevel level = source.getLevel();
        BiomeSource biomeSource = level.getChunkSource().getGenerator().getBiomeSource();
        String printable = target.asPrintable();
        Set<Holder<Biome>> candidates = biomeSource.possibleBiomes().stream()
                .filter(target).collect(Collectors.toUnmodifiableSet());
        if (candidates.isEmpty()) {
            // This generator cannot produce the biome at all; vanilla's
            // radius-exhausted error is also its cannot-exist error. Say
            // which loaded dimensions CAN, so the miss teaches something.
            StringBuilder dims = new StringBuilder();
            for (ServerLevel other : source.getServer().getAllLevels()) {
                if (other == level) {
                    continue;
                }
                if (other.getChunkSource().getGenerator().getBiomeSource()
                        .possibleBiomes().stream().anyMatch(target)) {
                    if (dims.length() > 0) {
                        dims.append(", ");
                    }
                    dims.append(other.dimension().identifier());
                }
            }
            Component message = Component.translatableEscape("commands.locate.biome.not_found", printable);
            if (dims.length() > 0) {
                message = Component.empty().append(message)
                        .append(Component.literal(" (generates in: " + dims + ")"));
            }
            source.sendFailure(message);
            return 0;
        }
        BlockPos origin = BlockPos.containing(source.getPosition());
        int[] sampleYs = Mth.outFromOrigin(origin.getY(), level.getMinY() + 1, level.getMaxY() + 1, VERT_STEP)
                .toArray();
        ClimateAccess sampler = ClimateAccess.of(level);
        MultiNoiseBiomeSource multiNoise =
                biomeSource instanceof MultiNoiseBiomeSource mn
                        && columnConstantClimate(sampler, origin, level.getMinY() + 1, level.getMaxY())
                        ? mn : null;
        AtomicBoolean abortFlag = new AtomicBoolean();
        SearchSession session = new SearchSession(source.getServer(), level.dimension(), source,
                printable, abortFlag::get);
        Task task = new Task(source.getServer(), level.dimension(), session, abortFlag,
                source.getEntity() instanceof ServerPlayer player ? player.getUUID() : "console-biome",
                candidates, count, origin, sampleYs,
                biomeSource, sampler, multiNoise);
        task.minDistSqr = (long) minDistanceBlocks * minDistanceBlocks;
        Task previous = ACTIVE.get(task.key);
        if (previous != null) {
            previous.abort();
            source.sendSuccess(() -> Component.literal("Previous search superseded.")
                    .withStyle(ChatFormatting.GRAY), false);
        }
        source.sendSuccess(() -> Component.literal(count == 1
                ? "Searching for the nearest " + printable + "…"
                : "Searching for the " + count + " nearest " + printable + "…")
                .withStyle(ChatFormatting.GRAY), false);
        if (source.getEntity() instanceof ServerPlayer player) {
            session.attachBossBar(player);
        }
        ACTIVE.put(task.key, task);
        workerExecutor().execute(task::run);
        return 1;
    }

    /**
     * The seed-finder observation behind the fast column scan: in vanilla's
     * router, five of the six climate functions (temperature, humidity,
     * continentalness, erosion, weirdness) are 2D - only depth varies with
     * y - so a column's five values need computing once, not once per y
     * sample. Datapacks can register 3D climate functions, so the shortcut
     * must be earned per world: this probes a few columns at the extreme
     * heights and requires bit-identical values before the shortcut is
     * allowed, and a standing 1-in-64 referee keeps comparing full samples
     * during searches (any disagreement revokes the shortcut for the
     * session). Non-multinoise sources always take the plain path.
     */
    private static boolean columnConstantClimate(ClimateAccess sampler, BlockPos origin,
            int yLow, int yHigh) {
        for (int i = 0; i < 4; i++) {
            int x = QuartPos.toBlock(QuartPos.fromBlock(origin.getX() + i * 1027));
            int z = QuartPos.toBlock(QuartPos.fromBlock(origin.getZ() - i * 913));
            int low = QuartPos.toBlock(QuartPos.fromBlock(yLow));
            int high = QuartPos.toBlock(QuartPos.fromBlock(yHigh));
            for (int dim = 0; dim < 5; dim++) {
                if (sampler.flat(dim, x, low, z) != sampler.flat(dim, x, high, z)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The other seed-finder idea, made sound: for climatically extreme
     * targets one cheap 2D dimension excludes most of the map (mushroom
     * fields by continentalness), so that dimension becomes a first test
     * per column, before the other four flat noises, every y sample and
     * every tree lookup. Everything is derived at runtime from the live
     * parameter list, never hardcoded.
     *
     * <p>A target's declared intervals are NOT a rejection rule: multinoise
     * is nearest-point, not containment, and a target wins outside its
     * declared interval wherever no non-target point is nearer. Vanilla's
     * underground biomes do exactly that (lush caves at humidity below its
     * declared 0.7, because every surface point sits at depth 0 or 1). An
     * earlier tier rejected every column outside the declared intervals,
     * guarded by a 1-in-64 referee that revoked it after the first miss;
     * the misses before the revocation were wrong answers (lush caves from
     * 0 100 0 on the golden seed answered 84 blocks farther than vanilla).
     * Only proofs remain: a column is skipped by its flat value only where
     * the box-cover proof (ProvenRejection) or the margin proof
     * (CertifiedMargins) shows that no target can win at any y, and a y
     * sample by its depth only where the margin proof shows it.
     *
     * @param dims the flat dimensions (t, h, c, e, w) that prove anything,
     *             the one proving the largest share of its range first
     * @param certified for each of them its proved rejection values, quantized,
     *                  merged, sorted [min,max] pairs, flattened
     * @param certifiedDepth proved rejection values of depth, same layout
     */
    record Prefilter(int[] dims, long[][] certified, long[] certifiedDepth) {

        /** Proved rejection of one y sample by its depth alone; see the
         * depth note in buildPrefilter. */
        boolean certifiedDepthRejects(long quantized) {
            return inside(certifiedDepth, quantized);
        }

        /**
         * True when the column's value of dimension {@code dims[i]} lies where
         * rejection is PROVED: some non-target point strictly beats every
         * target there, for every value of the other five dimensions.
         * Independent of the trust flags - a proof does not need a referee.
         */
        boolean certifiedRejects(int i, long quantized) {
            return inside(certified[i], quantized);
        }

        /** Lab diagnostics: this prefilter's verdicts for one quantized six-value sample. */
        String describe(long[] sample) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < dims.length; i++) {
                out.append("dim ").append(dims[i]).append(" certified ")
                        .append(java.util.Arrays.toString(certified[i]))
                        .append(" rejects ").append(certifiedRejects(i, sample[dims[i]])).append("; ");
            }
            return out.append("depth certified rejects ").append(certifiedDepthRejects(sample[5])).toString();
        }

        private static boolean inside(long[] flat, long quantized) {
            for (int i = 0; i < flat.length; i += 2) {
                if (quantized >= flat[i] && quantized <= flat[i + 1]) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * The covering bound that turns interval rejection into a proof.
     *
     * <p>Multinoise picks the parameter point with minimal fitness =
     * sum of squared per-dimension distances to the point's intervals plus
     * a squared offset (Climate.ParameterPoint.fitness). For a sample whose
     * chosen-dimension value t lies delta outside the target union U, every
     * target's fitness is at least delta^2 + offT^2 (its interval is inside
     * U, offT = the smallest target offset). If some non-target point j is
     * PROVABLY closer - dist_d(I_j, t)^2 + c'_j < delta^2 + offT^2, where
     * c'_j upper-bounds j's cost in every other dimension via the noise
     * functions' own minValue/maxValue bounds - the target cannot win, for
     * any y, on any datapack, with no referee needed.
     *
     * <p>On a ray outward from a union edge, h_j(t) = delta(t)^2 -
     * dist_d^2 - c'_j is monotone nondecreasing for every j whose interval
     * reaches the edge (the three regimes have derivative 2(a_j-u), 2 delta
     * and 2(b_j-u), all nonnegative there), so the smallest certified
     * distance per j is a binary search in exact long arithmetic, and the
     * side's margin is the minimum over j. Contributors whose interval ends
     * before the edge are skipped (their h decreases; ignoring them only
     * shrinks the certified region - conservative, never unsound). Interior
     * gaps use each edge's analysis on its own half, where delta is exactly
     * the distance to that edge.
     */
    private static final class CertifiedMargins {

        /** Interval distance to a point, quantized units. */
        static long dist(long min, long max, long t) {
            if (t < min) {
                return min - t;
            }
            return t > max ? t - max : 0;
        }

        /**
         * Minimal m >= 1 with m^2 > dist(I_j, u + dir*m)^2 + cPrime, or -1
         * when even `cap` does not certify. dir = +1 above the edge,
         * -1 below; monotonicity requires the interval to reach the edge
         * on that side (checked by the caller).
         */
        static long minCertified(long a, long b, long u, int dir, long cPrime, long extra, long cap) {
            long lo = 1;
            long hi = cap;
            if (!certifies(a, b, u, dir, cPrime, extra, hi)) {
                return -1;
            }
            while (lo < hi) {
                long mid = (lo + hi) >>> 1;
                if (certifies(a, b, u, dir, cPrime, extra, mid)) {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
            return lo;
        }

        static boolean certifies(long a, long b, long u, int dir, long cPrime, long extra, long m) {
            long t = u + dir * m;
            long d = dist(a, b, t) + extra;
            return m * m - d * d > cPrime;
        }

        /**
         * The certified margin on one side of one union edge: the smallest
         * distance beyond which SOME non-target point provably wins.
         * points rows: {a_j, b_j, cPrime_j, extra_j}. -1 when nothing certifies.
         */
        static long sideMargin(long[][] nonTarget, long u, int dir, long cap) {
            long best = -1;
            for (long[] j : nonTarget) {
                // j costs j[3] even inside its interval (ClimateMetric); with
                // that added, h_j is monotone only when the interval reaches
                // that much past the edge.
                boolean reaches = dir > 0 ? j[1] - j[3] >= u : j[0] + j[3] <= u;
                if (!reaches) {
                    continue;
                }
                long m = minCertified(j[0], j[1], u, dir, j[2], j[3], cap);
                if (m >= 0 && (best < 0 || m < best)) {
                    best = m;
                }
            }
            return best;
        }
    }

    private static long quantize(double value) {
        return Climate.quantizeCoord((float) value);
    }

    /**
     * Certified rejection intervals for one dimension: outside rays beyond
     * the union plus the provable middles of interior gaps. Empty when
     * nothing certifies.
     */
    private static long[] buildCertified(int dim, long[] union,
            List<long[]> nonTargetDim, long offTSquared, ClimateAccess sampler) {
        // c'_j already folded into nonTargetDim rows by the caller.
        long lo = quantize(sampler.min(dim));
        long hi = quantize(sampler.max(dim));
        long cap = Math.max(1, hi - lo);
        long[][] rows = nonTargetDim.toArray(new long[0][]);
        List<long[]> out = new ArrayList<>();
        long uMin = union[0];
        long uMax = union[union.length - 1];
        long below = CertifiedMargins.sideMargin(rows, uMin, -1, cap);
        if (below >= 0) {
            out.add(new long[]{Long.MIN_VALUE / 4, uMin - below});
        }
        long above = CertifiedMargins.sideMargin(rows, uMax, +1, cap);
        if (above >= 0) {
            out.add(new long[]{uMax + above, Long.MAX_VALUE / 4});
        }
        for (int i = 1; i * 2 < union.length; i++) {
            long g0 = union[i * 2 - 1];
            long g1 = union[i * 2];
            long half = (g1 - g0) / 2;
            long left = CertifiedMargins.sideMargin(rows, g0, +1, cap);
            long right = CertifiedMargins.sideMargin(rows, g1, -1, cap);
            long start = left >= 0 && left <= half ? g0 + left : Long.MAX_VALUE;
            long end = right >= 0 && right <= half ? g1 - right : Long.MIN_VALUE;
            if (left >= 0 && left <= half && !(right >= 0 && right <= half)) {
                end = g0 + half;
            }
            if (right >= 0 && right <= half && !(left >= 0 && left <= half)) {
                start = g1 - half;
            }
            if (start <= end) {
                out.add(new long[]{start, end});
            }
        }
        long[] flat = new long[out.size() * 2];
        for (int i = 0; i < out.size(); i++) {
            flat[i * 2] = out.get(i)[0];
            flat[i * 2 + 1] = out.get(i)[1];
        }
        return flat;
    }

    /** Never null: a prefilter that proves nothing has no flat dimensions and no depth intervals. */
    static Prefilter buildPrefilter(MultiNoiseBiomeSource multiNoise, Set<Holder<Biome>> candidates,
            ClimateAccess sampler) {
        var parameters = ((com.rasmus.locatemore.mixin.MultiNoiseBiomeSourceInvoker) multiNoise)
                .locatemore$parameters();
        var points = parameters.values();
        // Depth gets ONLY the margin proof: a y sample is skipped by depth
        // only where the margin bound PROVES the target cannot win (a
        // declared depth window was what the river referee shot down,
        // nearest-point wins just outside thin depth bands).
        List<long[]> depthRaw = new ArrayList<>();
        for (var pair : points) {
            if (candidates.contains(pair.getSecond())) {
                depthRaw.add(core(pair.getFirst().depth()));
            }
        }
        long[] certifiedDepth = depthRaw.isEmpty() ? new long[0]
                : certifiedForDim(5, mergeIntervals(depthRaw), points, candidates, sampler);
        // Every flat dimension that proves anything, the one proving the
        // largest share of its reachable range first: each proof stands on
        // its own, so a column is out as soon as one of its values is.
        ProvenRejection proof = ProvenRejection.of(points, candidates::contains);
        double[] shares = new double[5];
        long[][] certified = new long[5][];
        List<Integer> dims = new ArrayList<>();
        for (int dim = 0; dim < 5; dim++) {
            List<long[]> raw = new ArrayList<>();
            for (var pair : points) {
                if (candidates.contains(pair.getSecond())) {
                    raw.add(core(ProvenRejection.parameter(pair.getFirst(), dim)));
                }
            }
            if (raw.isEmpty()) {
                continue;
            }
            List<long[]> both = new ArrayList<>();
            for (long[] flat : new long[][]{proof.rejected(dim),
                    certifiedForDim(dim, mergeIntervals(raw), points, candidates, sampler)}) {
                for (int i = 0; i < flat.length; i += 2) {
                    both.add(new long[]{flat[i], flat[i + 1]});
                }
            }
            certified[dim] = mergeIntervals(both);
            shares[dim] = share(certified[dim], dim, sampler);
            if (shares[dim] > 0) {
                dims.add(dim);
            }
        }
        dims.sort(Comparator.comparingDouble(dim -> -shares[dim]));
        return new Prefilter(dims.stream().mapToInt(Integer::intValue).toArray(),
                dims.stream().map(dim -> certified[dim]).toArray(long[][]::new), certifiedDepth);
    }

    private static long[] core(Climate.Parameter parameter) {
        return new long[]{ClimateMetric.min(parameter), ClimateMetric.max(parameter)};
    }

    /** Share of the dimension's reachable quantized range (the sampler's
     * own bounds) that the flattened intervals cover. */
    private static double share(long[] flat, int dim, ClimateAccess sampler) {
        long lo = quantize(sampler.min(dim));
        long hi = quantize(sampler.max(dim));
        if (hi <= lo) {
            return 0;
        }
        long covered = 0;
        for (int i = 0; i < flat.length; i += 2) {
            long a = Math.max(flat[i], lo);
            long b = Math.min(flat[i + 1], hi);
            if (a <= b) {
                covered += b - a + 1;
            }
        }
        return Math.min(1.0, covered / (double) (hi - lo + 1));
    }

    /**
     * Certified rejection intervals for one dimension: c'_j per non-target
     * point over the five OTHER dimensions, bounded by the noise functions'
     * own min/max, minus the smallest target offset squared; then per-edge
     * margins (see CertifiedMargins).
     */
    private static long[] certifiedForDim(int dim, long[] union,
            List<? extends com.mojang.datafixers.util.Pair<Climate.ParameterPoint, Holder<Biome>>> points,
            Set<Holder<Biome>> candidates, ClimateAccess sampler) {
        long[] omegaLo = new long[6];
        long[] omegaHi = new long[6];
        for (int d = 0; d < 6; d++) {
            if (d == dim) {
                continue;
            }
            omegaLo[d] = quantize(sampler.min(d));
            omegaHi[d] = quantize(sampler.max(d));
        }
        long offTSquared = Long.MAX_VALUE;
        List<long[]> rows = new ArrayList<>();
        for (var pair : points) {
            Climate.ParameterPoint point = pair.getFirst();
            if (candidates.contains(pair.getSecond())) {
                offTSquared = Math.min(offTSquared, ClimateMetric.offsetSquared(point));
                continue;
            }
            long cPrime = ClimateMetric.offsetSquared(point);
            for (int d = 0; d < 6; d++) {
                if (d == dim) {
                    continue;
                }
                // Vanilla's distance is convex, so its maximum over the
                // reachable range is at one of the two ends.
                Climate.Parameter parameter = ProvenRejection.parameter(point, d);
                long worst = Math.max(parameter.distance(omegaLo[d]), parameter.distance(omegaHi[d]));
                cPrime += worst * worst;
            }
            Climate.Parameter chosen = ProvenRejection.parameter(point, dim);
            rows.add(new long[]{ClimateMetric.min(chosen), ClimateMetric.max(chosen), cPrime,
                    ClimateMetric.extra(chosen)});
        }
        // The bound compares against delta^2 + offT^2, so offT^2 comes off
        // every c'_j now that it is known.
        long offT2 = offTSquared == Long.MAX_VALUE ? 0 : offTSquared;
        for (long[] row : rows) {
            row[2] -= offT2;
        }
        return buildCertified(dim, union, rows, offT2, sampler);
    }

    /** Sorted, overlap-merged [min,max] pairs, flattened. */
    static long[] mergeIntervals(List<long[]> raw) {
        raw.sort(Comparator.comparingLong(a -> a[0]));
        List<long[]> merged = new ArrayList<>();
        for (long[] interval : raw) {
            if (!merged.isEmpty() && interval[0] <= merged.get(merged.size() - 1)[1]) {
                merged.get(merged.size() - 1)[1] =
                        Math.max(merged.get(merged.size() - 1)[1], interval[1]);
            } else {
                merged.add(new long[]{interval[0], interval[1]});
            }
        }
        long[] flat = new long[merged.size() * 2];
        for (int i = 0; i < merged.size(); i++) {
            flat[i * 2] = merged.get(i)[0];
            flat[i * 2 + 1] = merged.get(i)[1];
        }
        return flat;
    }

    private static final class Task {
        final MinecraftServer server;
        final ResourceKey<Level> dimension;
        final SearchSession session;
        final Object key;
        final Set<Holder<Biome>> candidates;
        final int count;
        final BlockPos origin;
        final int[] sampleYs;
        final BiomeSource biomeSource;
        final ClimateAccess sampler;
        /** Non-null only when the column-constant climate probe passed. */
        final MultiNoiseBiomeSource multiNoise;
        /**
         * Null until its proofs are ready: they take longer than finding a
         * nearby biome does, so the search starts without them and picks them
         * up between columns. It only ever skips columns that hold no target,
         * so when it arrives does not change any answer. See Prefilter.
         */
        volatile Prefilter prefilter;
        /**
         * What each sampling thread keeps between columns. A map of the task
         * and not a ThreadLocal: a Scan refers to its task, so the pool's
         * threads would hold on to every finished search.
         */
        private final Map<Thread, Scan> scans = new java.util.concurrent.ConcurrentHashMap<>();
        private final RivalCheck.Points<Holder<Biome>> points;

        private final class Scan {
            /** Caching climate view; see ClimateAccess.cursor. */
            final ClimateAccess climate = sampler.cursor(multiNoise != null);
            /** One slot per sampled height, separately north and south of the
             * origin: a band alternates between the two sides. */
            final RivalCheck<Holder<Biome>> rivals = new RivalCheck<>(points, sampleYs.length * 2);
            /** Quantized sample in ClimateAccess' dimension order. */
            final long[] sample = new long[6];
        }

        final AtomicBoolean aborted;

        /** Hits nearer than this are dropped at the accept site, and whole
         * inner rings are skipped exactly: ring r's farthest column sits at
         * r*32*sqrt(2), pure grid geometry with no worldgen input, so the
         * skip needs no referee. */
        long minDistSqr;
        /** When set, results complete this future instead of going to chat. */
        volatile java.util.concurrent.CompletableFuture<List<BlockPos>> apiSink;

        Task(MinecraftServer server, ResourceKey<Level> dimension, SearchSession session,
                AtomicBoolean aborted, Object key,
                Set<Holder<Biome>> candidates, int count, BlockPos origin, int[] sampleYs,
                BiomeSource biomeSource, ClimateAccess sampler, MultiNoiseBiomeSource multiNoise) {
            this.server = server;
            this.dimension = dimension;
            this.session = session;
            this.aborted = aborted;
            this.key = key;
            this.candidates = candidates;
            this.count = count;
            this.origin = origin;
            this.sampleYs = sampleYs;
            this.biomeSource = biomeSource;
            this.sampler = sampler;
            this.multiNoise = multiNoise;
            this.points = multiNoise == null ? null : new RivalCheck.Points<>(
                    ((com.rasmus.locatemore.mixin.MultiNoiseBiomeSourceInvoker) multiNoise)
                            .locatemore$parameters().values(), candidates::contains);
        }

        void abort() {
            if (aborted.compareAndSet(false, true)) {
                session.closeBossBar();
            }
        }

        void run() {
            long startNanos = System.nanoTime();
            try {
                PrefilterKey prefilterKey = multiNoise == null ? null : prefilterKey(multiNoise, candidates, sampler);
                if (prefilterKey != null) {
                    prefilter = PREFILTERS.get(prefilterKey);
                }
                List<Hit> hits = search(startNanos, prefilterKey);
                if (!aborted.get()) {
                    finish(hits, startNanos, null);
                }
            } catch (Throwable t) {
                if (!aborted.get()) {
                    LOGGER.error("Async biome locate failed", t);
                    finish(List.of(), startNanos, t);
                }
            } finally {
                ACTIVE.remove(key, this);
                session.closeBossBar();
            }
        }

        private record Hit(BlockPos pos, long distSqr) {
        }

        /** Columns in the first parallel batch. */
        private static final int FIRST_BATCH = 1024;
        /** Later batches grow with the searched area up to this many columns:
         * a far sweep hands the pool enough work at a time to stay busy, and a
         * search never samples much more than it had already covered. */
        private static final int MAX_BATCH = 16_384;

        private List<Hit> search(long startNanos, PrefilterKey prefilterKey)
                throws InterruptedException, java.util.concurrent.ExecutionException {
            long radius = Config.biomeMaxDistanceBlocks();
            long separationSqr = (long) Config.biomeSeparationBlocks() * Config.biomeSeparationBlocks();
            long wallClockMs = Config.wallClockSeconds() * 1000L;
            long stepSqr = (long) HORIZ_STEP * HORIZ_STEP;
            // Everything at a squared grid distance of end or more is out of range.
            long end = radius * radius / stepSqr + 1;

            // Exact order over vanilla's own sample grid, sampled in
            // parallel: one distance band after the other fans out across the
            // structure engine's math pool, and its hits are then taken in
            // ascending distance (ColumnBand). Acceptance, separation and
            // streaming all happen sequentially, exactly as a single-threaded
            // loop would - the pool only computes the samples.
            long from = Math.min(end, (minDistSqr + stepSqr - 1) / stepSqr);
            List<Hit> hits = new ArrayList<>();
            long columns = 0;
            List<java.util.concurrent.Callable<Void>> samplers = new ArrayList<>();
            boolean proofsRequested = prefilterKey == null || prefilter != null;

            while (!aborted.get() && hits.size() < count && from < end) {
                int size = (int) Math.min(MAX_BATCH, Math.max(FIRST_BATCH, columns / 4));
                long to = Math.min(end, from + Math.max(1, (long) (size / Math.PI)));
                ColumnBand band = ColumnBand.of(from, to);
                from = to;
                samplers.clear();
                // Many columns per callable: one future per column is pure
                // scheduling overhead at millions of columns. Each callable
                // takes neighbours on the map, where the last winner is the
                // best guess for the next (RivalCheck).
                BlockPos[] found = new BlockPos[band.size()];
                final int chunk = Math.max(64, size / 64);
                for (int start = 0; start < band.size(); start += chunk) {
                    final int first = start;
                    final int last = Math.min(band.size(), start + chunk);
                    samplers.add(() -> {
                        Scan scan = scans.computeIfAbsent(Thread.currentThread(), thread -> new Scan());
                        for (int i = first; i < last; i++) {
                            found[i] = sampleColumn(scan, origin.getX() + band.x(i) * HORIZ_STEP,
                                    origin.getZ() + band.z(i) * HORIZ_STEP);
                        }
                        return null;
                    });
                }
                for (java.util.concurrent.Future<Void> sampled : AsyncLocate.sharedMathPool().invokeAll(samplers)) {
                    // A failed sample fails the search: going on without it
                    // could name a farther place as the nearest.
                    sampled.get();
                }
                columns += band.size();
                long[] order = java.util.stream.IntStream.range(0, found.length)
                        .filter(i -> found[i] != null).mapToLong(band::order).sorted().toArray();
                for (long key : order) {
                    if (hits.size() >= count) {
                        break;
                    }
                    int i = ColumnBand.index(key);
                    if (farEnough(hits, found[i], separationSqr)) {
                        Hit hit = new Hit(found[i], band.distSqr(i) * stepSqr);
                        hits.add(hit);
                        streamHit(hits.size(), hit);
                    }
                }
                if ((System.nanoTime() - startNanos) / 1_000_000L > wallClockMs) {
                    break;
                }
                if (!proofsRequested && hits.size() < count) {
                    proofsRequested = true;
                    AsyncLocate.sharedMathPool().execute(() -> prefilter = PREFILTERS.computeIfAbsent(
                            prefilterKey, key -> buildPrefilter(multiNoise, candidates, sampler)));
                }
                pushProgress(hits.size(), columns, startNanos);
            }
            return hits;
        }

        /** Vanilla's column scan: y out from the player's own height, first
         * match wins the column. Runs on the math pool. When the climate
         * probe passed, the five 2D climate values are computed once and
         * only depth per y (see columnConstantClimate); coordinates are
         * quart-aligned exactly as Sampler.sample would, so the shortcut is
         * bit-identical to the plain path wherever the referee looks. */
        private BlockPos sampleColumn(Scan scan, int x, int z) {
            int noiseX = QuartPos.fromBlock(x);
            int noiseZ = QuartPos.fromBlock(z);
            if (multiNoise == null || !CLIMATE_TRUSTED.get()) {
                return sampleColumnPlain(x, z, noiseX, noiseZ);
            }
            Prefilter prefilter = this.prefilter;
            int blockX = QuartPos.toBlock(noiseX);
            int blockZ = QuartPos.toBlock(noiseZ);
            int flatY = QuartPos.toBlock(QuartPos.fromBlock(sampleYs[0]));
            // Deterministic 1-in-64 standing referee: these columns also run
            // the plain sampler and must agree, or the shortcut is revoked.
            // The prefilter's tripwire rides along: on referee columns a
            // proved rejection is not acted on, and a hit there means the
            // proof machinery itself is wrong.
            // Columns sit 8 quarts apart, so the low three bits of noiseX
            // and noiseZ are origin-constant: any mask on them would make
            // the referee rate origin-dependent (for 7 of 8 origins, zero).
            // Shifting those bits away first makes the 1-in-64 rate hold
            // for every origin. The plain sampler shares nothing with the
            // cursor and costs many times as much, so a referee column asks
            // it about one y, a different one from column to column.
            boolean referee = (((noiseX >> 3) ^ (noiseZ >> 3)) & 63) == 0;
            int refereeY = referee ? Math.floorMod((noiseX >> 3) * 31 + (noiseZ >> 9), sampleYs.length) : -1;
            boolean certifiedRejected = false;
            ClimateAccess climate = scan.climate;
            long[] sample = scan.sample;
            if (prefilter != null && CERTIFIED_TRUSTED.get()) {
                for (int i = 0; i < prefilter.dims().length; i++) {
                    long value = Climate.quantizeCoord(climate.flat(prefilter.dims()[i], blockX, flatY, blockZ));
                    if (prefilter.certifiedRejects(i, value)) {
                        // Proved, not trusted: no referee, no trust flag. Referee
                        // columns still run the full scan as a tripwire on the
                        // margin math itself; a hit there is a bug, not drift.
                        if (!referee) {
                            return null;
                        }
                        certifiedRejected = true;
                        break;
                    }
                }
            }
            for (int dim = 0; dim < 5; dim++) {
                sample[dim] = Climate.quantizeCoord(climate.flat(dim, blockX, flatY, blockZ));
            }
            int side = z < origin.getZ() ? 0 : sampleYs.length;
            // A per-y depth window (skip tree lookups when depth misses the
            // target's declared intervals) was implemented and WITHDRAWN:
            // multinoise is nearest-point, and rivers win at samples whose
            // depth sits just outside their thin declared band - the referee
            // caught the miss on vanilla within one battery run. Do not
            // reintroduce without the certified margin machinery.
            for (int i = 0; i < sampleYs.length; i++) {
                int y = sampleYs[i];
                int blockY = QuartPos.toBlock(QuartPos.fromBlock(y));
                sample[5] = Climate.quantizeCoord(climate.depth(blockX, blockY, blockZ));
                // Proved-by-depth skip: no tree lookup for a y whose depth
                // certifiably cannot host the target, or where a known point
                // beats every target. Referee columns never skip and trip the
                // contradiction alarm below instead.
                boolean depthCertSkip = CERTIFIED_TRUSTED.get()
                        && (prefilter != null && prefilter.certifiedDepthRejects(sample[5])
                                || scan.rivals.beatsTargets(side + i, sample));
                if (depthCertSkip && !referee) {
                    continue;
                }
                Holder<Biome> biome = multiNoise.getNoiseBiome(new Climate.TargetPoint(
                        sample[0], sample[1], sample[2], sample[3], sample[5], sample[4]));
                if (i == refereeY) {
                    Holder<Biome> plain = sampler.biome(biomeSource,
                            noiseX, QuartPos.fromBlock(y), noiseZ);
                    if (plain != biome) {
                        CLIMATE_TRUSTED.set(false);
                        if (CLIMATE_WARNED.compareAndSet(false, true)) {
                            LOGGER.warn("Climate referee disagreement at column {},{} y {} in {}: the "
                                            + "column-constant shortcut predicted {} but the full sampler "
                                            + "says {}. The shortcut is disabled for this session; results "
                                            + "stay correct, but please report this line.",
                                    x, z, y, dimension.identifier(), biome, plain);
                        }
                        return sampleColumnPlain(x, z, noiseX, noiseZ);
                    }
                }
                if (candidates.contains(biome)) {
                    if (certifiedRejected || depthCertSkip) {
                        // Should be impossible by the covering and margin proofs.
                        LOGGER.error("CERTIFIED prefilter contradiction at column {},{} y {} in {}: "
                                        + "the proof rejected a column whose full scan found {}. "
                                        + "This is a bug in the prefilter proofs - please report. "
                                        + "Disabling all interval shortcuts for this session.",
                                x, z, y, dimension.identifier(), biome);
                        CERTIFIED_TRUSTED.set(false);
                    }
                    return new BlockPos(x, y, z);
                }
                scan.rivals.remember(side + i, biome, sample);
            }
            return null;
        }

        private BlockPos sampleColumnPlain(int x, int z, int noiseX, int noiseZ) {
            for (int y : sampleYs) {
                Holder<Biome> biome = sampler.biome(biomeSource,
                        noiseX, QuartPos.fromBlock(y), noiseZ);
                if (candidates.contains(biome)) {
                    return new BlockPos(x, y, z);
                }
            }
            return null;
        }

        private static boolean farEnough(List<Hit> hits, BlockPos pos, long separationSqr) {
            for (Hit hit : hits) {
                long dx = hit.pos().getX() - pos.getX();
                long dz = hit.pos().getZ() - pos.getZ();
                if (dx * dx + dz * dz < separationSqr) {
                    return false;
                }
            }
            return true;
        }

        private void streamHit(int number, Hit hit) {
            if (apiSink != null) {
                return;
            }
            session.chat(() -> hitLine(number, hit.pos(), hit.distSqr(), session.printable, origin, session.viewer));
        }

        /**
         * Same vanilla client lang keys as the structure lines, with the y
         * included: unlike structures, the biome result's height is the
         * point (a deep dark at -40 is not "here, but lower").
         */
        private static Component hitLine(int number, BlockPos pos, long distSqr, String printable,
                BlockPos origin, HitPresentation.Viewer viewer) {
            int distance = Mth.floor(Mth.sqrt((float) distSqr));
            String heading = distance >= 16
                    ? HitPresentation.octant(pos.getX() - origin.getX(), pos.getZ() - origin.getZ())
                    : "away";
            String name = HitPresentation.trackName(printable, number);
            return Component.literal(number + ". ")
                    .append(HitPresentation.coordinates(pos, true, viewer))
                    .append(Component.literal(" (" + distance + " blocks " + heading + ")"))
                    .append(HitPresentation.buttons(pos.getX(), pos.getY(), pos.getY(), pos.getZ(), name, viewer));
        }

        private void pushProgress(int found, long columns, long startNanos) {
            long elapsed = (System.nanoTime() - startNanos) / 1_000_000_000L;
            session.progress(Math.min(1.0F, found / (float) count),
                    () -> "Locating " + session.printable + ": " + found + "/" + count
                            + " found, " + columns + " columns, " + elapsed + " s");
        }

        private void finish(List<Hit> hits, long startNanos, Throwable error) {
            long tookMs = (System.nanoTime() - startNanos) / 1_000_000L;
            session.closeBossBar();
            java.util.concurrent.CompletableFuture<List<BlockPos>> sink = apiSink;
            if (sink != null) {
                List<BlockPos> positions = hits.stream().map(Hit::pos).toList();
                if (error != null) {
                    server.execute(() -> sink.completeExceptionally(error));
                } else {
                    server.execute(() -> sink.complete(positions));
                }
                return;
            }
            if (error != null) {
                session.fail(Component.literal("Search failed: "
                        + error.getClass().getSimpleName() + " (see log)"));
                return;
            }
            if (hits.isEmpty()) {
                session.fail(Component.translatableEscape(
                        "commands.locate.biome.not_found", session.printable));
                return;
            }
            String note = hits.size() < count
                    ? " - only " + hits.size() + " of " + count + " within "
                            + Config.biomeMaxDistanceBlocks() + " blocks/budget" : "";
            final String line = (count == 1 && hits.size() == 1
                    ? "Nearest " + session.printable
                    : hits.size() + " nearest " + session.printable)
                    + " (" + tookMs + " ms" + note + ")";
            session.chat(() -> Component.literal(line).withStyle(ChatFormatting.GRAY));
        }
    }
}
