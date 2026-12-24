package io.papermc.paper.world;

import java.util.Random;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.RandomTickSections;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
public class RandomTickSectionsTest {

    private static final int CHUNKS = 3;
    private static final int SECTIONS = 24;

    private final PalettedContainerFactory factory = PalettedContainerFactory.create(RegistryHelper.registryAccess());

    /**
     * Edits sections directly and replaces entries of the section arrays, and compares the visited sections with a look at every section.
     */
    @Test
    public void sameSectionsAsFullWalk() {
        final BlockState[] states = {
            Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.WATER.defaultBlockState(), Blocks.LAVA.defaultBlockState()
        };
        int ticking = 0;
        for (int seed = 0; seed < 60; seed++) {
            final Random random = new Random(seed);
            final boolean shareSections = seed % 3 == 0;
            final LevelChunkSection[][] chunks = new LevelChunkSection[CHUNKS][SECTIONS];
            final RandomTickSections[] tracked = new RandomTickSections[CHUNKS];
            for (int chunk = 0; chunk < CHUNKS; chunk++) {
                for (int i = 0; i < SECTIONS; i++) {
                    chunks[chunk][i] = this.section();
                }
                tracked[chunk] = new RandomTickSections(chunks[chunk]);
            }

            for (int step = 0; step < 2_000; step++) {
                final int chunk = random.nextInt(CHUNKS);
                final int index = random.nextInt(SECTIONS);
                final LevelChunkSection section = chunks[chunk][index];
                final int x = random.nextInt(2);
                final BlockState state = states[random.nextInt(states.length)];
                switch (random.nextInt(12)) {
                    case 0 -> {
                        // a new section with content, put straight into the array
                        final LevelChunkSection replacement = this.section();
                        replacement.setBlockState(x, 0, 0, state);
                        chunks[chunk][index] = replacement;
                    }
                    case 1 -> chunks[chunk][index] = section.copy();
                    case 2 -> {
                        // blocks changed behind the counters, then recounted
                        section.getStates().set(x, 0, 0, state);
                        section.recalcBlockCounts();
                    }
                    case 3 -> {
                        if (shareSections && random.nextInt(20) == 0) {
                            chunks[random.nextInt(CHUNKS)][random.nextInt(SECTIONS)] = section;
                        }
                    }
                    default -> section.setBlockState(x, 0, 0, state);
                }

                if (random.nextInt(3) == 0) {
                    ticking += compare(chunks[chunk], tracked[chunk], random, states);
                }
            }
        }
        assertTrue(ticking > 10_000, "ticking " + ticking);
    }

    // The walk also edits sections of the same chunk, like a random tick does
    private static int compare(final LevelChunkSection[] sections, final RandomTickSections tracked, final Random random, final BlockState[] states) {
        int count = 0;
        int next = tracked.next(0);
        for (int i = 0; i < SECTIONS; i++) {
            if (!sections[i].isRandomlyTickingBlocks()) {
                if (next == i) {
                    next = tracked.next(i + 1); // allowed: looked at without need
                }
                continue;
            }
            assertEquals(i, next);
            count++;
            if (random.nextInt(3) == 0) {
                sections[random.nextInt(SECTIONS)].setBlockState(random.nextInt(2), 0, 0, states[random.nextInt(states.length)]);
            }
            next = tracked.next(i + 1);
        }
        assertEquals(SECTIONS, next);
        return count;
    }

    private LevelChunkSection section() {
        return new LevelChunkSection(this.factory, null, null, 0);
    }
}
