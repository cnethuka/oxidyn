package dev.oxidyn.gen;

import com.mojang.serialization.Lifecycle;
import dev.oxidyn.ffi.Natives;
import dev.oxidyn.mixin.gen.LevelChunkSectionAccessor;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The bulk writer against doFill's per-block loop, on real native fill output.
 * Compared byte for byte: every section's serialized palette and storage, its
 * three counters, both heightmaps and the post-processing lists.
 */
class ChunkWriterTest {
    private static HolderLookup.Provider registries;
    private static Registry<Biome> biomes;
    // make sure the interesting cases actually came up somewhere
    private static int widestPalette;
    private static int scheduledMarks;

    @BeforeAll
    static void setUp() {
        assumeTrue(Runtime.version().feature() >= 22, "native path needs Java 22+");
        assertNotNull(Natives.get(), Natives.status());
        registries = VanillaRegistries.createLookup();
        // a section only needs plains to exist
        MappedRegistry<Biome> registry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        registry.register(Biomes.PLAINS, registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value(),
                RegistrationInfo.BUILT_IN);
        biomes = registry;
    }

    @Test
    void overworld() {
        // spawn, an ocean-ish spot, deep ore vein country, far out
        for (int[] c : new int[][]{{0, 0}, {-3, 7}, {40, -12}, {-1000, 2500}, {100000, -50000}, {7, 7}, {-20, 31}}) {
            compare(NoiseGeneratorSettings.OVERWORLD, 12345L, c[0], c[1]);
        }
        assertTrue(widestPalette >= 5, "expected some ore-vein sections, widest palette was " + widestPalette);
        assertTrue(scheduledMarks > 0, "expected some fluid post-processing marks");
    }

    @Test
    void amplifiedNetherFloatingIslands() {
        compare(NoiseGeneratorSettings.AMPLIFIED, 987654321L, -55, 3);
        // the nether's default fluid is lava, so two output codes share a block
        compare(NoiseGeneratorSettings.NETHER, 7L, 0, 0);
        compare(NoiseGeneratorSettings.NETHER, 7L, 12, -40);
        compare(NoiseGeneratorSettings.FLOATING_ISLANDS, 9L, 30, 30);
    }

    @Test
    void sectionThatIsNotFreshFallsBack() {
        NoiseGeneratorSettings settings = settings(NoiseGeneratorSettings.OVERWORLD);
        Setup s = setup(NoiseGeneratorSettings.OVERWORLD, 1L, 3, 3);
        ProtoChunk chunk = s.chunk();
        // something already in a section the fill covers
        chunk.getSection(chunk.getSectionIndex(10)).setBlockState(1, 10 & 15, 1, Blocks.GLASS.defaultBlockState());
        boolean[] used = new boolean[1];
        locked(chunk, s, () -> used[0] = ChunkWriter.bulk(NativeChunkFill.states(settings), chunk, s.out(), s.ns().minY(),
                s.minCellY(), s.cellCountY(), s.ns().getCellWidth(), s.ns().getCellHeight(), s.minX(), s.minZ()));
        assertFalse(used[0], "bulk writer should refuse a section that already has blocks");
    }

    /** ./gradlew test -Pbench -Prun_jdk=22 --tests dev.oxidyn.gen.ChunkWriterTest */
    @Test
    @Tag("bench")
    void bench() {
        Setup[] setups = new Setup[16];
        for (int i = 0; i < setups.length; i++) setups[i] = setup(NoiseGeneratorSettings.OVERWORLD, 12345L, i % 4, i / 4);
        BlockState[] states = NativeChunkFill.states(setups[0].settings());
        int cellW = setups[0].ns().getCellWidth();
        int cellH = setups[0].ns().getCellHeight();
        int[] n = {0};
        java.util.function.Consumer<Boolean> run = useBulk -> {
            Setup s = setups[n[0]++ % setups.length];
            ProtoChunk chunk = s.chunk();
            locked(chunk, s, () -> {
                if (useBulk) {
                    ChunkWriter.bulk(states, chunk, s.out(), s.ns().minY(), s.minCellY(), s.cellCountY(), cellW, cellH, s.minX(), s.minZ());
                } else {
                    ChunkWriter.perBlock(states, chunk, s.out(), s.minCellY(), s.cellCountY(), cellW, cellH, s.minX(), s.minZ());
                }
            });
        };
        // creating the ProtoChunk is part of both; measure it on its own to take it out
        double create = time(() -> {
            Setup s = setups[n[0]++ % setups.length];
            locked(s.chunk(), s, () -> { });
        });
        double perBlock = time(() -> run.accept(false)) - create;
        double bulk = time(() -> run.accept(true)) - create;
        System.out.printf("BENCH writing one chunk: per block %.3f ms, bulk %.3f ms, %.1fx%n", perBlock, bulk, perBlock / bulk);
    }

    private static double time(Runnable r) {
        long end = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < end) r.run();
        int count = 0;
        long t0 = System.nanoTime();
        while (System.nanoTime() - t0 < 6_000_000_000L) {
            r.run();
            count++;
        }
        return (System.nanoTime() - t0) / 1e6 / count;
    }

    private record Setup(NoiseGeneratorSettings settings, NoiseSettings ns, byte[] out, int minCellY, int cellCountY,
                         int minX, int minZ, LevelHeightAccessor height, ChunkPos pos) {
        ProtoChunk chunk() {
            return new ProtoChunk(pos, UpgradeData.EMPTY, height, biomes, null);
        }
    }

    private static Setup setup(ResourceKey<NoiseGeneratorSettings> key, long seed, int chunkX, int chunkZ) {
        NoiseGeneratorSettings settings = settings(key);
        RandomState random = RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), seed);
        LevelHeightAccessor height = LevelHeightAccessor.create(settings.noiseSettings().minY(), settings.noiseSettings().height());
        NoiseSettings ns = settings.noiseSettings().clampToHeightAccessor(height);
        int minCellY = Mth.floorDiv(ns.minY(), ns.getCellHeight());
        int cellCountY = Mth.floorDiv(ns.height(), ns.getCellHeight());
        int minX = chunkX * 16;
        int minZ = chunkZ * 16;
        Beardifier beard = new Beardifier(new ObjectArrayList<Beardifier.Rigid>().iterator(),
                new ObjectArrayList<JigsawJunction>().iterator());
        byte[] out = NativeChunkFill.compute(settings, ns, random, beard, minX, minZ, cellCountY);
        assertNotNull(out, key + " should fill natively");
        return new Setup(settings, ns, out, minCellY, cellCountY, minX, minZ, height, new ChunkPos(chunkX, chunkZ));
    }

    private static void compare(ResourceKey<NoiseGeneratorSettings> key, long seed, int chunkX, int chunkZ) {
        Setup s = setup(key, seed, chunkX, chunkZ);
        BlockState[] states = NativeChunkFill.states(s.settings());
        int cellW = s.ns().getCellWidth();
        int cellH = s.ns().getCellHeight();

        ProtoChunk vanilla = s.chunk();
        locked(vanilla, s, () -> ChunkWriter.perBlock(states, vanilla, s.out(), s.minCellY(), s.cellCountY(),
                cellW, cellH, s.minX(), s.minZ()));

        ProtoChunk bulk = s.chunk();
        boolean[] used = new boolean[1];
        locked(bulk, s, () -> used[0] = ChunkWriter.bulk(states, bulk, s.out(), s.ns().minY(), s.minCellY(),
                s.cellCountY(), cellW, cellH, s.minX(), s.minZ()));
        assertTrue(used[0], "bulk writer should handle a fresh chunk");

        String where = key.location() + " chunk " + chunkX + ", " + chunkZ;
        for (int i = 0; i < vanilla.getSectionsCount(); i++) {
            LevelChunkSection a = vanilla.getSection(i);
            LevelChunkSection b = bulk.getSection(i);
            assertEquals(hex(a), hex(b), where + ": section " + i + " palette/storage");
            LevelChunkSectionAccessor ca = (LevelChunkSectionAccessor) a;
            LevelChunkSectionAccessor cb = (LevelChunkSectionAccessor) b;
            assertEquals(ca.oxidyn$nonEmptyBlockCount(), cb.oxidyn$nonEmptyBlockCount(), where + ": section " + i + " non-empty count");
            assertEquals(ca.oxidyn$tickingBlockCount(), cb.oxidyn$tickingBlockCount(), where + ": section " + i + " ticking blocks");
            assertEquals(ca.oxidyn$tickingFluidCount(), cb.oxidyn$tickingFluidCount(), where + ": section " + i + " ticking fluids");
            widestPalette = Math.max(widestPalette, paletteSize(a));
            assertTrue(Objects.equals(vanilla.getPostProcessing()[i], bulk.getPostProcessing()[i]), where + ": section " + i + " post-processing");
            if (vanilla.getPostProcessing()[i] != null) scheduledMarks += vanilla.getPostProcessing()[i].size();
        }
        for (Heightmap.Types type : new Heightmap.Types[]{Heightmap.Types.OCEAN_FLOOR_WG, Heightmap.Types.WORLD_SURFACE_WG}) {
            assertArrayEquals(vanilla.getOrCreateHeightmapUnprimed(type).getRawData(),
                    bulk.getOrCreateHeightmapUnprimed(type).getRawData(), where + ": heightmap " + type);
        }
    }

    /** Locks the sections the fill covers, like fillFromNoise does around doFill. */
    private static void locked(ProtoChunk chunk, Setup s, Runnable body) {
        int top = chunk.getSectionIndex(s.cellCountY() * s.ns().getCellHeight() - 1 + s.ns().minY());
        int bottom = chunk.getSectionIndex(s.ns().minY());
        for (int i = top; i >= bottom; i--) chunk.getSection(i).acquire();
        try {
            body.run();
        } finally {
            for (int i = top; i >= bottom; i--) chunk.getSection(i).release();
        }
    }

    /** The section's container as the network serializer writes it: bits, palette, raw storage. */
    private static String hex(LevelChunkSection section) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        section.getStates().write(buf);
        return ByteBufUtil.hexDump(buf);
    }

    private static int paletteSize(LevelChunkSection section) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        section.getStates().write(buf);
        int bits = buf.readByte();
        return bits == 0 ? 1 : buf.readVarInt();
    }

    private static NoiseGeneratorSettings settings(ResourceKey<NoiseGeneratorSettings> key) {
        return registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
    }
}
