package dev.allay.api;

import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Iterates blocks in a box using chunk sections directly: skips unloaded chunks (never loads them), empty
 * sections, and sections whose palette cannot contain a match.
 */
public final class BlockScan {
    public interface Visitor {
        /** Return false to stop early. */
        boolean visit(BlockPos.MutableBlockPos pos, BlockState state);
    }

    public record Result(long examined, int unloadedChunks, boolean stoppedEarly) {}

    private BlockScan() {}

    public static Result scan(Level level, BlockPos min, BlockPos max, @Nullable Predicate<BlockState> paletteFilter, Visitor v) {
        int minY = Math.max(min.getY(), level.getMinBuildHeight());
        int maxY = Math.min(max.getY(), level.getMaxBuildHeight() - 1);
        long examined = 0;
        int unloaded = 0;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int cx = SectionPos.blockToSectionCoord(min.getX()); cx <= SectionPos.blockToSectionCoord(max.getX()); cx++) {
            for (int cz = SectionPos.blockToSectionCoord(min.getZ()); cz <= SectionPos.blockToSectionCoord(max.getZ()); cz++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) {
                    unloaded++;
                    continue;
                }
                LevelChunkSection[] sections = chunk.getSections();
                for (int sy = SectionPos.blockToSectionCoord(minY); sy <= SectionPos.blockToSectionCoord(maxY); sy++) {
                    int idx = level.getSectionIndexFromSectionY(sy);
                    if (idx < 0 || idx >= sections.length) continue;
                    LevelChunkSection sec = sections[idx];
                    if (sec == null) continue;
                    boolean onlyAir = sec.hasOnlyAir();
                    if (paletteFilter != null && (onlyAir || !sec.maybeHas(paletteFilter))) continue;
                    int x0 = Math.max(min.getX(), cx << 4), x1 = Math.min(max.getX(), (cx << 4) + 15);
                    int z0 = Math.max(min.getZ(), cz << 4), z1 = Math.min(max.getZ(), (cz << 4) + 15);
                    int y0 = Math.max(minY, sy << 4), y1 = Math.min(maxY, (sy << 4) + 15);
                    for (int y = y0; y <= y1; y++) {
                        for (int z = z0; z <= z1; z++) {
                            for (int x = x0; x <= x1; x++) {
                                examined++;
                                BlockState st = onlyAir ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : sec.getBlockState(x & 15, y & 15, z & 15);
                                m.set(x, y, z);
                                if (!v.visit(m, st)) return new Result(examined, unloaded, true);
                            }
                        }
                    }
                }
            }
        }
        return new Result(examined, unloaded, false);
    }

    public static long volume(BlockPos a, BlockPos b) {
        return (long) (Math.abs(a.getX() - b.getX()) + 1) * (Math.abs(a.getY() - b.getY()) + 1) * (Math.abs(a.getZ() - b.getZ()) + 1);
    }

    public static BlockPos min(BlockPos a, BlockPos b) {
        return new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
    }

    public static BlockPos max(BlockPos a, BlockPos b) {
        return new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
    }
}
