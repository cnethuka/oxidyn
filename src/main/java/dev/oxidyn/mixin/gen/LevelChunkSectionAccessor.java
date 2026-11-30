package dev.oxidyn.mixin.gen;

import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The bulk writer fills a section's container in one go and sets its counters itself. */
@Mixin(LevelChunkSection.class)
public interface LevelChunkSectionAccessor {
    @Accessor("nonEmptyBlockCount")
    short oxidyn$nonEmptyBlockCount();

    @Accessor("nonEmptyBlockCount")
    void oxidyn$setNonEmptyBlockCount(short count);

    @Accessor("tickingBlockCount")
    short oxidyn$tickingBlockCount();

    @Accessor("tickingBlockCount")
    void oxidyn$setTickingBlockCount(short count);

    @Accessor("tickingFluidCount")
    short oxidyn$tickingFluidCount();

    @Accessor("tickingFluidCount")
    void oxidyn$setTickingFluidCount(short count);
}
