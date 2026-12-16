package dev.allay.actor;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * Grid A* for a player-sized walker: walk (incl. diagonals), step up one block, drop up to three, climb ladders,
 * swim. No block breaking or placing (agents can mine obstacles explicitly). Unloaded chunks are walls.
 */
public final class PathFinder {
    public record Result(List<BlockPos> path, boolean complete, int expanded, @Nullable String failure) {}

    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private final Level level;
    private final Long2ObjectOpenHashMap<BlockState> cache = new Long2ObjectOpenHashMap<>();

    private PathFinder(Level level) {
        this.level = level;
    }

    /** The terrain predicates for many questions within one tick (block states are cached: do not keep it). */
    public static PathFinder terrain(Level level) {
        return new PathFinder(level);
    }

    private static final class Node implements Comparable<Node> {
        final BlockPos pos;
        final double g;
        final double f;
        final double h;
        final @Nullable Node parent;

        Node(BlockPos pos, double g, double h, @Nullable Node parent) {
            this.pos = pos;
            this.g = g;
            this.h = h;
            this.f = g + h * 1.2; // mildly greedy: faster, near-optimal paths
            this.parent = parent;
        }

        @Override
        public int compareTo(Node o) {
            return Double.compare(f, o.f);
        }
    }

    /**
     * @param start feet position of the walker
     * @param goal  accepted end positions (feet)
     * @param target used for the heuristic
     */
    public static Result find(Level level, BlockPos start, Predicate<BlockPos> goal, BlockPos target, int maxNodes) {
        return find(level, start, goal, target, maxNodes, null);
    }

    /**
     * @param goals every standable cell that satisfies {@code goal}, if known: a long search then also looks from the
     *              goal's side, and stops as soon as that side turns out to be closed off (a cave pocket, a 2-high ledge)
     */
    public static Result find(Level level, BlockPos start, Predicate<BlockPos> goal, BlockPos target, int maxNodes, @Nullable List<BlockPos> goals) {
        return new PathFinder(level).run(start, goal, target, maxNodes, goals);
    }

    /** A route through open air for a flying player (feet cells with room for the body): no ground needed. */
    public static Result findFlight(Level level, BlockPos start, Predicate<BlockPos> goal, BlockPos target, int maxNodes) {
        PathFinder f = new PathFinder(level);
        f.flying = true;
        return f.run(start, goal, target, maxNodes, null);
    }

    /** Whether a player's body fits with the feet at {@code p} (no ground needed; not in lava, fire or the like). */
    public static boolean fitsAt(Level level, BlockPos p) {
        return new PathFinder(level).open2(p);
    }

    /** Height the feet rest at when standing at {@code p}. */
    public static double floorAt(Level level, BlockPos p) {
        return new PathFinder(level).floor(p);
    }

    private boolean flying;

    /** Whether a player's feet can rest at {@code p} (used to fix up targets that point into the ground). */
    public static boolean standableAt(Level level, BlockPos p) {
        return new PathFinder(level).standable(p);
    }

    /** Whether the block at {@code p} would block a player's body. */
    public static boolean solidAt(Level level, BlockPos p) {
        return !new PathFinder(level).passable(p);
    }

    /** Nodes after which a search that has not arrived yet checks whether the goal can be reached at all. */
    private static final int CHECK_GOAL_AFTER = 3_000, GOAL_SIDE_MAX = 600;

    private Result run(BlockPos start, Predicate<BlockPos> goal, BlockPos target, int maxNodes, @Nullable List<BlockPos> goals) {
        if (!flying && !standable(start) && standable(start.above())) start = start.above();
        PriorityQueue<Node> open = new PriorityQueue<>();
        Long2ObjectOpenHashMap<Node> best = new Long2ObjectOpenHashMap<>();
        Node s = new Node(start, 0, h(start, target), null);
        open.add(s);
        best.put(start.asLong(), s);
        Node closest = s;
        int expanded = 0;
        while (!open.isEmpty() && expanded < maxNodes) {
            Node n = open.poll();
            if (n != best.get(n.pos.asLong())) continue; // stale entry
            expanded++;
            if (expanded == CHECK_GOAL_AFTER && goals != null && closedOff(goals, best)) {
                return new Result(closest == s ? List.of() : reconstruct(closest), false, expanded, "closed_off");
            }
            if (goal.test(n.pos)) return new Result(reconstruct(n), true, expanded, null);
            if (n.h < closest.h) closest = n;
            for (Move m : flying ? airNeighbours(n.pos) : neighbours(n.pos)) {
                double g = n.g + m.cost;
                Node prev = best.get(m.to.asLong());
                if (prev != null && prev.g <= g) continue;
                Node next = new Node(m.to, g, h(m.to, target), n);
                best.put(m.to.asLong(), next);
                open.add(next);
            }
        }
        String why = open.isEmpty() ? "no_path" : "search_limit";
        return new Result(closest == s ? List.of() : reconstruct(closest), false, expanded, why);
    }

    /** Whether no route leads from {@code start} to any of the goal cells because their side is closed off (false: unknown). */
    public static boolean closedOff(Level level, BlockPos start, List<BlockPos> goals) {
        Long2ObjectOpenHashMap<Node> reached = new Long2ObjectOpenHashMap<>();
        reached.put(start.asLong(), new Node(start, 0, 0, null));
        return new PathFinder(level).closedOff(goals, reached);
    }

    private record Move(BlockPos to, double cost) {}

    /**
     * Walks the moves backwards from the goal cells. True when that runs out of cells without meeting anything the
     * search has reached: no route exists, however long the forward search would go on. False when undecided.
     */
    private boolean closedOff(List<BlockPos> goals, Long2ObjectOpenHashMap<Node> reached) {
        java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>(goals);
        java.util.Set<BlockPos> seen = new java.util.HashSet<>(goals);
        java.util.Map<BlockPos, java.util.Set<BlockPos>> moves = new java.util.HashMap<>();
        while (!queue.isEmpty()) {
            BlockPos q = queue.poll();
            if (reached.containsKey(q.asLong())) return false;
            if (seen.size() > GOAL_SIDE_MAX) return false;
            // One move changes the height by -3 (a drop) to +2 (out of water onto a ledge).
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int dy = -2; dy <= 3; dy++) {
                BlockPos from = q.offset(dx, dy, dz);
                // Unknown terrain next to the goal: a way in may exist there.
                if (state(from) == null && level.isInWorldBounds(from)) return false;
                if (seen.contains(from) || !standableOrSwim(from)) continue;
                var to = moves.computeIfAbsent(from, f -> {
                    java.util.Set<BlockPos> t = new java.util.HashSet<>();
                    for (Move m : neighbours(f)) t.add(m.to);
                    return t;
                });
                if (to.contains(q)) {
                    seen.add(from);
                    queue.add(from);
                }
            }
        }
        return true;
    }

    /** Flying: the 26 cells around, never squeezing past a corner (every cell the body sweeps through must be open). */
    private List<Move> airNeighbours(BlockPos p) {
        List<Move> out = new ArrayList<>(26);
        for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
            if (dx == 0 && dy == 0 && dz == 0) continue;
            boolean free = true;
            for (int x = 0; x <= Math.abs(dx) && free; x++) for (int y = 0; y <= Math.abs(dy) && free; y++) for (int z = 0; z <= Math.abs(dz) && free; z++) {
                free = open2(p.offset(x * dx, y * dy, z * dz));
            }
            if (!free) continue;
            BlockPos to = p.offset(dx, dy, dz);
            out.add(new Move(to, Math.sqrt(dx * dx + dy * dy + dz * dz) + (isWater(to) ? 4 : 0)));
        }
        return out;
    }

    private List<Move> neighbours(BlockPos p) {
        List<Move> out = new ArrayList<>(12);
        boolean inWater = isWater(p);
        for (int[] d : DIRS) {
            boolean diag = d[0] != 0 && d[1] != 0;
            BlockPos m = p.offset(d[0], 0, d[1]);
            if (diag) {
                // Don't cut corners: both orthogonal neighbours must be open at feet and head height.
                if (!open2(p.offset(d[0], 0, 0)) || !open2(p.offset(0, 0, d[1]))) continue;
            }
            double base = diag ? 1.414 : 1.0;
            if (standable(m)) {
                out.add(new Move(m, base + penalty(m)));
                continue;
            }
            // Step up one block (jump): needs headroom above us, and a jump only lifts the feet about 1.25 blocks, so
            // not from a low block (slab, campfire) onto a full block a whole step higher.
            if (!diag && passable(p.above(2)) && standable(m.above()) && (inWater || floor(m.above()) - floor(p) <= 1.2)) {
                out.add(new Move(m.above(), base + 1.0 + penalty(m.above())));
                continue;
            }
            // Climb out of water: a swimmer at the surface (jump held, pushing against the block) gets onto a low
            // ledge such as a raft's slab deck, at most half a block above the surface. A full block is too high.
            if (!diag && inWater && !isWater(p.above()) && passable(p.above(2)) && lowLedge(m.above())
                    && standable(m.above(2))) {
                out.add(new Move(m.above(2), base + 2.0 + penalty(m.above(2))));
                continue;
            }
            // Drop down up to 3 blocks.
            if (open2(m)) {
                for (int k = 1; k <= 3; k++) {
                    BlockPos f = m.below(k);
                    if (!passable(f)) break;
                    if (standable(f)) {
                        out.add(new Move(f, base + 0.5 * k + penalty(f)));
                        break;
                    }
                }
            }
        }
        // Ladders/vines and water: vertical movement.
        if ((climbable(p) || inWater) && standableOrSwim(p.above()) && passable(p.above(2))) out.add(new Move(p.above(), 1.5));
        if ((climbable(p.below()) || isWater(p.below())) && passable(p.below())) out.add(new Move(p.below(), 1.2));
        return out;
    }

    private static double h(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX(), dy = a.getY() - b.getY(), dz = a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static List<BlockPos> reconstruct(Node n) {
        List<BlockPos> path = new ArrayList<>();
        for (Node x = n; x != null; x = x.parent) path.add(x.pos);
        Collections.reverse(path);
        return path;
    }

    // ---- terrain predicates -----------------------------------------------------------------------------------

    private @Nullable BlockState state(BlockPos p) {
        long k = p.asLong();
        BlockState s = cache.get(k);
        if (s == null) {
            if (!level.isLoaded(p) || p.getY() < level.getMinBuildHeight() || p.getY() >= level.getMaxBuildHeight()) return null;
            s = level.getBlockState(p);
            cache.put(k, s);
        }
        return s;
    }

    private boolean hazard(BlockState s) {
        return s.is(BlockTags.FIRE) || s.is(Blocks.CACTUS) || s.is(Blocks.MAGMA_BLOCK) || s.is(Blocks.SWEET_BERRY_BUSH)
                || s.is(Blocks.WITHER_ROSE) || s.is(Blocks.POWDER_SNOW)
                // Only a lit campfire burns: shipwreck decks (OceanBlock 2) are full of unlit ones.
                || (s.is(BlockTags.CAMPFIRES) && s.getOptionalValue(net.minecraft.world.level.block.CampfireBlock.LIT).orElse(true))
                || s.getFluidState().is(FluidTags.LAVA);
    }

    /** Player body can occupy this block. */
    public boolean passable(BlockPos p) {
        BlockState s = state(p);
        if (s == null || hazard(s)) return false;
        return s.getCollisionShape(level, p).isEmpty();
    }

    private boolean open2(BlockPos p) {
        return passable(p) && passable(p.above());
    }

    private boolean isWater(BlockPos p) {
        BlockState s = state(p);
        return s != null && s.getFluidState().is(FluidTags.WATER);
    }

    private boolean climbable(BlockPos p) {
        BlockState s = state(p);
        return s != null && s.is(BlockTags.CLIMBABLE);
    }

    /** Feet can be here: body fits and there is something to stand on (or water/ladder to hold us). */
    public boolean standable(BlockPos p) {
        if (!open2(p)) return false;
        if (isWater(p) || climbable(p)) return true;
        BlockState below = state(p.below());
        if (below == null || hazard(below)) return false;
        VoxelShape shape = below.getCollisionShape(level, p.below());
        return !shape.isEmpty() && shape.max(net.minecraft.core.Direction.Axis.Y) <= 1.0;
    }

    /** Height the feet rest at when standing at {@code p}: the collision top of the block under it. */
    double floor(BlockPos p) {
        BlockState below = state(p.below());
        if (below == null) return p.getY();
        VoxelShape shape = below.getCollisionShape(level, p.below());
        if (shape.isEmpty()) return p.getY();
        double top = shape.max(net.minecraft.core.Direction.Axis.Y);
        return top < 1.0 ? p.getY() - 1 + top : p.getY();
    }

    /** A block whose collision top is at most half a block up (bottom slab, trapdoor, carpet). */
    private boolean lowLedge(BlockPos p) {
        BlockState s = state(p);
        if (s == null || hazard(s)) return false;
        VoxelShape shape = s.getCollisionShape(level, p);
        return !shape.isEmpty() && shape.max(net.minecraft.core.Direction.Axis.Y) <= 0.5;
    }

    private boolean standableOrSwim(BlockPos p) {
        return standable(p) || (passable(p) && (isWater(p) || climbable(p)));
    }

    private double penalty(BlockPos p) {
        BlockState s = state(p);
        if (s == null) return 0;
        if (s.is(Blocks.COBWEB)) return 8;
        // Swim at the surface: a route a block under it runs out of air on long swims.
        if (isWater(p)) return isWater(p.above()) ? 3.0 : 1.5;
        BlockState below = state(p.below());
        if (below != null && (below.is(Blocks.SOUL_SAND) || below.is(Blocks.HONEY_BLOCK))) return 1;
        return 0;
    }
}
