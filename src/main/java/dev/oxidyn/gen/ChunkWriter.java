package dev.oxidyn.gen;

import dev.oxidyn.mixin.gen.LevelChunkSectionAccessor;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.core.SectionPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Writes the native fill's output into a chunk.
 *
 * <p>doFill places blocks one at a time: a palette lookup and storage write
 * per block, two heightmap updates per block. On a freshly created chunk the
 * end result of all that is fully predictable, so the bulk path builds it
 * directly:
 * <ul>
 *   <li>each section ends up with a 4-bit linear palette holding air (from the
 *   empty starting palette) followed by the block types in the order doFill
 *   first places them, and storage with 0 wherever nothing was placed</li>
 *   <li>the section counters follow setBlockState's per-block rules (which
 *   don't quite match recalcBlockCounts for fluids)</li>
 *   <li>top-down placement into a fresh heightmap means only the highest
 *   qualifying block of a column ever changes it</li>
 *   <li>post-processing marks are an ordered list, so they keep doFill's order</li>
 * </ul>
 * Anything that doesn't look fresh goes through the per-block path instead,
 * which is doFill's own loop.
 */
final class ChunkWriter {
    private static final int SCHEDULE = 0x80;
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    // serialized size of a brand-new, single-value air container
    private static final int FRESH_SIZE = new PalettedContainer<>(
            Block.BLOCK_STATE_REGISTRY, AIR, PalettedContainer.Strategy.SECTION_STATES).getSerializedSize();
    // a linear palette holds 16 entries; air plus our block types must fit
    private static final int MAX_PALETTE = 16;

    private ChunkWriter() {
    }

    static void write(BlockState[] states, ChunkAccess chunk, byte[] out, int minY, int minCellY, int cellCountY,
                      int cellW, int cellH, int minX, int minZ) {
        if (!bulk(states, chunk, out, minY, minCellY, cellCountY, cellW, cellH, minX, minZ)) {
            perBlock(states, chunk, out, minCellY, cellCountY, cellW, cellH, minX, minZ);
        }
    }

    /** @return false (having changed nothing) if the chunk isn't in the state the shortcut assumes */
    static boolean bulk(BlockState[] states, ChunkAccess chunk, byte[] out, int minY, int minCellY, int cellCountY,
                        int cellW, int cellH, int minX, int minZ) {
        int firstY = minCellY * cellH;
        int rows = cellCountY * cellH;
        int minBuild = chunk.getMinBuildHeight();
        // fillFromNoise only locks the sections from minY up, so the ranges have to line up
        if (firstY != minY || firstY < minBuild || firstY + rows > chunk.getMaxBuildHeight()) return false;
        if (states.length + 1 > MAX_PALETTE) return false;
        // post-processing sort keys keep the block index in 20 bits; even the tallest
        // allowed world (4064 blocks) fits, but check rather than assume
        if (out.length >= 1 << 20) return false;

        Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        Heightmap surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                if (oceanFloor.getFirstAvailable(x, z) != minBuild || surface.getFirstAvailable(x, z) != minBuild) return false;
            }
        }
        int lowSection = chunk.getSectionIndex(firstY);
        int highSection = chunk.getSectionIndex(firstY + rows - 1);
        for (int si = lowSection; si <= highSection; si++) {
            if (!fresh(chunk.getSection(si))) return false;
        }

        // per output code: what it is, and what setBlockState / the heightmaps make of it
        int codes = states.length;
        boolean[] placed = new boolean[codes];
        boolean[] nonEmpty = new boolean[codes];
        boolean[] ticking = new boolean[codes];
        boolean[] fluid = new boolean[codes];
        boolean[] oceanOpaque = new boolean[codes];
        boolean[] surfaceOpaque = new boolean[codes];
        for (int c = 0; c < codes; c++) {
            BlockState s = states[c];
            placed[c] = s != AIR;
            nonEmpty[c] = !s.isEmpty();
            ticking[c] = nonEmpty[c] && s.isRandomlyTicking();
            fluid[c] = !s.getFluidState().isEmpty();
            oceanOpaque[c] = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(s);
            surfaceOpaque[c] = Heightmap.Types.WORLD_SURFACE_WG.isOpaque().test(s);
        }

        // doFill visits cell x, cell z, y top-down, then x and z inside the cell; split
        // that order into the part that depends on the column and the part inside a cell
        int cells = 16 / cellW;
        int[] cellColumn = new int[256];
        int[] inCell = new int[256];
        for (int i = 0; i < 256; i++) {
            int x = i & 15;
            int z = i >> 4;
            cellColumn[i] = (x / cellW) * cells + z / cellW;
            inCell[i] = (x % cellW) * cellW + z % cellW;
        }
        for (int si = lowSection; si <= highSection; si++) {
            int base = SectionPos.sectionToBlockCoord(chunk.getSectionYFromSectionIndex(si));
            int yLow = Math.max(base, firstY);
            int yHigh = Math.min(base + 15, firstY + rows - 1);
            writeSection(chunk.getSection(si), states, out, base, yLow, yHigh, firstY, cellW, cellColumn, inCell,
                    placed, nonEmpty, ticking, fluid);
        }

        // heightmaps: topmost qualifying block per column is the only update that sticks
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                boolean oceanDone = false;
                boolean surfaceDone = false;
                for (int y = firstY + rows - 1; y >= firstY && !(oceanDone && surfaceDone); y--) {
                    int code = out[((y - firstY) * 16 + z) * 16 + x] & 0x7F;
                    if (!placed[code]) continue;
                    if (!oceanDone && oceanOpaque[code]) {
                        oceanFloor.update(x, y, z, states[code]);
                        oceanDone = true;
                    }
                    if (!surfaceDone && surfaceOpaque[code]) {
                        surface.update(x, y, z, states[code]);
                        surfaceDone = true;
                    }
                }
            }
        }

        markPostProcessing(states, chunk, out, firstY, rows, cellW, minX, minZ, placed, fluid, cellColumn, inCell);
        return true;
    }

    /** A section straight out of chunk creation: single-value air palette, all counters zero. */
    private static boolean fresh(LevelChunkSection section) {
        LevelChunkSectionAccessor a = (LevelChunkSectionAccessor) section;
        PalettedContainer<BlockState> c = section.getStates();
        return a.oxidyn$nonEmptyBlockCount() == 0 && a.oxidyn$tickingBlockCount() == 0 && a.oxidyn$tickingFluidCount() == 0
                && c.getSerializedSize() == FRESH_SIZE && !c.maybeHas(s -> s != AIR);
    }

    private static void writeSection(LevelChunkSection section, BlockState[] states, byte[] out, int base, int yLow, int yHigh,
                                     int firstY, int cellW, int[] cellColumn, int[] inCell, boolean[] placed,
                                     boolean[] nonEmpty, boolean[] ticking, boolean[] fluid) {
        int codes = states.length;
        int[] count = new int[codes];
        long[] firstRank = new long[codes];
        Arrays.fill(firstRank, Long.MAX_VALUE);
        int cellArea = cellW * cellW;
        long perCellColumn = (long) (yHigh - yLow + 1) * cellArea;

        // count blocks per code and find where doFill first places each one in this section
        for (int y = yLow; y <= yHigh; y++) {
            int row = (y - firstY) * 256;
            long yPart = (long) (yHigh - y) * cellArea;
            for (int i = 0; i < 256; i++) {
                int code = out[row + i] & 0x7F;
                if (!placed[code]) continue;
                count[code]++;
                long rank = cellColumn[i] * perCellColumn + yPart + inCell[i];
                if (rank < firstRank[code]) firstRank[code] = rank;
            }
        }

        // palette: air first, then block types by first placement (two codes can share a state)
        List<BlockState> palette = new ArrayList<>(codes + 1);
        palette.add(AIR);
        Integer[] order = new Integer[codes];
        for (int c = 0; c < codes; c++) order[c] = c;
        Arrays.sort(order, (a, b) -> Long.compare(firstRank[a], firstRank[b]));
        int[] paletteId = new int[codes];
        int nonEmptyCount = 0;
        int tickingCount = 0;
        int fluidCount = 0;
        for (int c : order) {
            if (count[c] == 0) continue;
            int id = palette.indexOf(states[c]);
            if (id < 0) {
                id = palette.size();
                palette.add(states[c]);
            }
            paletteId[c] = id;
            if (nonEmpty[c]) nonEmptyCount += count[c];
            if (ticking[c]) tickingCount += count[c];
            if (fluid[c]) fluidCount += count[c];
        }
        if (palette.size() == 1) return; // nothing placed here, stays single-value air like in vanilla

        // 4 bits per block, 16 per long; section index (y, z, x) lines up with our row layout
        long[] raw = new long[256];
        for (int y = yLow; y <= yHigh; y++) {
            int row = (y - firstY) * 256;
            int index = (y - base) * 256;
            for (int i = 0; i < 256; i++) {
                int code = out[row + i] & 0x7F;
                if (!placed[code]) continue;
                int at = index + i;
                raw[at >> 4] |= (long) paletteId[code] << ((at & 15) << 2);
            }
        }

        // PalettedContainer.read builds exactly the linear-palette data doFill ends up with
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(2 + palette.size() * 3 + 3 + raw.length * 8));
        buf.writeByte(4);
        buf.writeVarInt(palette.size());
        for (BlockState s : palette) buf.writeVarInt(Block.BLOCK_STATE_REGISTRY.getId(s));
        buf.writeLongArray(raw);
        // fillFromNoise holds this section's lock and read() takes it as well; hand it
        // over for the call and take it back, so the lock ends up exactly as it was
        section.release();
        try {
            section.getStates().read(buf);
        } finally {
            section.acquire();
        }

        LevelChunkSectionAccessor a = (LevelChunkSectionAccessor) section;
        a.oxidyn$setNonEmptyBlockCount((short) nonEmptyCount);
        a.oxidyn$setTickingBlockCount((short) tickingCount);
        a.oxidyn$setTickingFluidCount((short) fluidCount);
    }

    private static void markPostProcessing(BlockState[] states, ChunkAccess chunk, byte[] out, int firstY, int rows,
                                           int cellW, int minX, int minZ, boolean[] placed, boolean[] fluid,
                                           int[] cellColumn, int[] inCell) {
        // the marks end up in an ordered list per section, so they have to be added in
        // doFill's order; collect the (few) flagged blocks, then sort them into it
        int cellArea = cellW * cellW;
        long perCellColumn = (long) rows * cellArea;
        int topY = firstY + rows - 1;
        long[] keys = null;
        int n = 0;
        for (int at = 0; at < out.length; at++) {
            int code = out[at] & 0xFF;
            if ((code & SCHEDULE) == 0 || !placed[code & 0x7F] || !fluid[code & 0x7F]) continue;
            int i = at & 255;
            int y = firstY + (at >> 8);
            long rank = cellColumn[i] * perCellColumn + (long) (topY - y) * cellArea + inCell[i];
            if (keys == null) keys = new long[64];
            else if (n == keys.length) keys = Arrays.copyOf(keys, n * 2);
            // rank in the high bits, block index in the low 20 (out holds < 2^20 entries)
            keys[n++] = rank << 20 | at;
        }
        if (n == 0) return;
        Arrays.sort(keys, 0, n);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int k = 0; k < n; k++) {
            int at = (int) (keys[k] & 0xFFFFF);
            pos.set(minX + (at & 15), firstY + (at >> 8), minZ + ((at >> 4) & 15));
            chunk.markPosForPostprocessing(pos);
        }
    }

    /** doFill's own block-writing loop, block by block. */
    static void perBlock(BlockState[] states, ChunkAccess chunk, byte[] out, int minCellY, int cellCountY,
                         int cellW, int cellH, int minX, int minZ) {
        Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        Heightmap surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int firstY = minCellY * cellH;
        int cells = 16 / cellW;

        for (int cx = 0; cx < cells; cx++) {
            for (int cz = 0; cz < cells; cz++) {
                int sectionIndex = chunk.getSectionsCount() - 1;
                LevelChunkSection section = chunk.getSection(sectionIndex);
                for (int cy = cellCountY - 1; cy >= 0; cy--) {
                    for (int iy = cellH - 1; iy >= 0; iy--) {
                        int y = (minCellY + cy) * cellH + iy;
                        int ly = y & 15;
                        int si = chunk.getSectionIndex(y);
                        if (sectionIndex != si) {
                            sectionIndex = si;
                            section = chunk.getSection(si);
                        }
                        for (int ix = 0; ix < cellW; ix++) {
                            int x = minX + cx * cellW + ix;
                            int lx = x & 15;
                            for (int iz = 0; iz < cellW; iz++) {
                                int z = minZ + cz * cellW + iz;
                                int lz = z & 15;
                                int code = out[((y - firstY) * 16 + lz) * 16 + lx] & 0xFF;
                                BlockState state = states[code & 0x7F];
                                if (state != AIR) {
                                    section.setBlockState(lx, ly, lz, state, false);
                                    oceanFloor.update(lx, y, lz, state);
                                    surface.update(lx, y, lz, state);
                                    if ((code & SCHEDULE) != 0 && !state.getFluidState().isEmpty()) {
                                        pos.set(x, y, z);
                                        chunk.markPosForPostprocessing(pos);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
