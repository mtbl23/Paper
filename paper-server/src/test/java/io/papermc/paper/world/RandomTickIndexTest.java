package io.papermc.paper.world;

import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.ObjIntConsumer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.RandomTickIndex;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;
import sun.reflect.ReflectionFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
public class RandomTickIndexTest {

    static {
        System.setProperty("opt.randomTickSkip.check", "true"); // read when the class is loaded
    }

    private static final BlockState TICKING = Blocks.GRASS_BLOCK.defaultBlockState();
    private static final BlockState NOT_TICKING = Blocks.STONE.defaultBlockState();
    private static final int[][] LAYOUTS = {
        {}, {1}, {256}, {0, 256, 0, 40}, {4096}, {4095, 7}, {1500, 1500, 1500}, {3, 0, 0, 1}, {}, {0, 700}, {16}, {256}, {256, 2}, {}, {}, {90},
        {256}, {256}, {}, {2048, 1}
    };

    private final PalettedContainerFactory factory = PalettedContainerFactory.create(RegistryHelper.registryAccess());

    /** Hits per section and ice picks follow the binomial distribution, and every ticking block of a section is hit equally often. */
    @Test
    public void sameDistributionAsSinglePicks() {
        for (final int speed : new int[] {1, 3, 50, 5_000}) {
            final int ticks = speed == 5_000 ? 3_000 : speed == 50 ? 60_000 : 400_000;
            for (final boolean skip : new boolean[] {true, false}) {
                final LevelChunk[] chunks = this.chunks();
                final Counter counter = new Counter(chunks);
                final SimpleThreadUnsafeRandom random = new SimpleThreadUnsafeRandom(speed * 31L + 5L);
                final RandomTickIndex index = new RandomTickIndex();
                final int slots = chunks.length * 5; // section 0 to 3, then ice
                final int[] before = new int[slots];
                final double[] sum = new double[slots];
                final double[] squares = new double[slots];
                final double[] none = new double[slots];
                double productSum = 0.0; // of two sections of different chunks
                for (int tick = 0; tick < ticks; tick++) {
                    if (skip) {
                        index.tick(chunks, chunks.length, speed, true, random, counter);
                    } else {
                        singlePicks(chunks, speed, random, counter);
                    }
                    for (int slot = 0; slot < slots; slot++) {
                        final int hits = counter.hits[slot] - before[slot];
                        before[slot] = counter.hits[slot];
                        sum[slot] += hits;
                        squares[slot] += (double)hits * hits;
                        none[slot] += hits == 0 ? 1 : 0;
                        if (slot == 2 * 5) {
                            productSum += (double)hits * (counter.hits[11 * 5] - before[11 * 5]);
                        }
                    }
                }

                final String name = "speed " + speed + " skip " + skip + " slot ";
                for (int slot = 0; slot < slots; slot++) {
                    final int[] layout = LAYOUTS[slot / 5];
                    final int section = slot % 5;
                    final double p = section == 4 ? 1.0 / 48.0 : section < layout.length ? layout[section] / 4096.0 : 0.0;
                    final double mean = speed * p;
                    final double variance = speed * p * (1.0 - p);
                    near(name + slot + " mean", mean, sum[slot] / ticks, Math.sqrt(variance / ticks));
                    final double noHit = Math.pow(1.0 - p, speed);
                    near(name + slot + " none", noHit, none[slot] / ticks, Math.sqrt(noHit * (1.0 - noHit) / ticks));
                    final double measured = squares[slot] / ticks - (sum[slot] / ticks) * (sum[slot] / ticks);
                    final double fourth = variance * (1.0 + 3.0 * (speed - 2.0) * p * (1.0 - p)); // central moment
                    near(name + slot + " variance", variance, measured, Math.sqrt(Math.max(0.0, fourth - variance * variance) / ticks) + 1.0E-4 * variance);
                }
                final double mean = speed * 256 / 4096.0;
                final double variance = mean * (1.0 - 256 / 4096.0);
                near(name + "product", mean * mean, productSum / ticks, Math.sqrt((variance * variance + 2.0 * mean * mean * variance) / ticks));

                // single blocks of the sections with 256 ticking blocks
                double chi = 0.0;
                for (final int chunk : new int[] {2, 11, 16, 17}) {
                    for (int block = 0; block < 256; block++) {
                        final double expected = ticks * (double)speed / 4096.0;
                        final double difference = counter.blocks[chunk][block] - expected;
                        chi += difference * difference / expected;
                    }
                }
                assertTrue(Math.abs(chi - 1024.0) < 5.0 * Math.sqrt(2.0 * 1024.0), name + "chi " + chi);
            }
        }
    }

    /**
     * Every hit removes the block from the ticking ones, and turns on a block in the chunk after it, which must then be hit in the same tick
     * with the usual odds. The survivors are known exactly: a pick hits a block with 1 / 4096.
     */
    @Test
    public void changesDuringTheTickCount() {
        for (final int speed : new int[] {3, 700}) {
            final double[] removed = new double[2];
            final double[] secondary = new double[2];
            double expected = 0.0;
            double count = 0.0;
            for (final boolean skip : new boolean[] {true, false}) {
                final int mode = skip ? 0 : 1;
                final SimpleThreadUnsafeRandom random = new SimpleThreadUnsafeRandom(99L + speed);
                final int rounds = 100;
                final int ticks = 3_000 / speed;
                expected = 0.0;
                count = 0.0;
                for (int round = 0; round < rounds; round++) {
                    final int size = 24;
                    final LevelChunk[] chunks = new LevelChunk[size];
                    for (int i = 0; i < size; i++) {
                        chunks[i] = this.chunk(i, (i & 1) == 0 ? new int[] {600} : new int[] {});
                    }
                    final RandomTickIndex index = new RandomTickIndex();
                    final RandomTickIndex.Ticker ticker = new Ticker((chunk, location) -> {
                        final int position = chunk.getPos().x();
                        set(chunk.getSections()[0], location, NOT_TICKING);
                        if ((position & 1) == 0) {
                            removed[mode]++;
                            set(chunks[position + 1].getSections()[0], location, TICKING);
                        } else {
                            secondary[mode]++;
                        }
                    });
                    for (int tick = 0; tick < ticks; tick++) {
                        if (skip) {
                            index.tick(chunks, size, speed, false, random, ticker);
                        } else {
                            singlePicks(chunks, speed, random, ticker);
                        }
                    }
                    count += size / 2 * 600;
                    expected += size / 2 * 600 * (1.0 - Math.pow(1.0 - 1.0 / 4096.0, ticks * speed));
                }
            }
            final double p = expected / count;
            final double deviation = Math.sqrt(count * p * (1.0 - p));
            near("removed", expected, removed[0], deviation);
            near("removed, single picks", expected, removed[1], deviation);
            near("secondary", secondary[1], secondary[0], Math.sqrt(secondary[0] + secondary[1]));
            assertTrue(secondary[0] > 50_000, "secondary " + secondary[0]);
        }
    }

    /** Chunks come, go and move, sections are edited directly. The check of the index throws if a skipped chunk has other counts. */
    @Test
    public void followsTheChunks() {
        final Random random = new Random(3L);
        final SimpleThreadUnsafeRandom ticks = new SimpleThreadUnsafeRandom(4L);
        final RandomTickIndex index = new RandomTickIndex();
        final List<LevelChunk> pool = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            pool.add(this.chunk(i, random.nextBoolean() ? new int[] {random.nextInt(300), random.nextInt(3)} : new int[] {}));
        }
        final List<LevelChunk> ticking = new ArrayList<>(pool.subList(0, 100));
        final List<LevelChunk> idle = new ArrayList<>(pool.subList(100, 150));
        final RandomTickIndex.Ticker ticker = new Ticker((chunk, location) -> {
            assertTrue(chunk.getSections()[0].getBlockState(0, 0, 0) != null);
            set(pool.get(random.nextInt(150)).getSections()[random.nextInt(4)], random.nextInt(4096), random.nextBoolean() ? TICKING : NOT_TICKING);
        });
        for (int tick = 0; tick < 20_000; tick++) {
            for (int i = random.nextInt(4); i > 0; i--) {
                if (random.nextBoolean() && ticking.size() > 1) {
                    // like ReferenceList: the last one takes the place
                    final int slot = random.nextInt(ticking.size());
                    idle.add(ticking.get(slot));
                    ticking.set(slot, ticking.getLast());
                    ticking.removeLast();
                } else if (!idle.isEmpty()) {
                    ticking.add(idle.remove(random.nextInt(idle.size())));
                }
            }
            for (int i = random.nextInt(4); i > 0; i--) {
                final LevelChunkSection section = pool.get(random.nextInt(150)).getSections()[random.nextInt(4)];
                if (random.nextInt(8) == 0) {
                    section.getStates().set(random.nextInt(16), 0, 0, random.nextBoolean() ? TICKING : NOT_TICKING);
                    section.recalcBlockCounts();
                } else {
                    set(section, random.nextInt(4096), random.nextBoolean() ? TICKING : NOT_TICKING);
                }
            }
            index.tick(ticking.toArray(new LevelChunk[0]), ticking.size(), 1, false, ticks, ticker);
        }
    }

    /** A section that is put into the array of a chunk is found after at most one sweep. */
    @Test
    public void findsReplacedSections() {
        final LevelChunk[] chunks = new LevelChunk[40];
        for (int i = 0; i < chunks.length; i++) {
            chunks[i] = this.chunk(i, new int[] {});
        }
        final RandomTickIndex index = new RandomTickIndex();
        final SimpleThreadUnsafeRandom random = new SimpleThreadUnsafeRandom(1L);
        final Counter counter = new Counter(chunks);
        for (int tick = 0; tick < 40; tick++) {
            index.tick(chunks, chunks.length, 3, false, random, counter);
        }
        assertEquals(0, Arrays.stream(counter.hits).sum());
        for (final LevelChunk chunk : chunks) {
            chunk.getSections()[2] = this.section(4096);
        }
        for (int tick = 0; tick < RandomTickIndex.SWEEP_INTERVAL; tick++) {
            index.tick(chunks, chunks.length, 3, false, random, counter);
        }
        Arrays.fill(counter.hits, 0);
        index.tick(chunks, chunks.length, 3, false, random, counter);
        assertEquals(40 * 3, Arrays.stream(counter.hits).sum());
    }

    // The loop of ServerLevel#optimiseRandomTick and tickChunk with one draw per pick
    private static void singlePicks(final LevelChunk[] chunks, final int speed, final SimpleThreadUnsafeRandom random, final RandomTickIndex.Ticker ticker) {
        for (final LevelChunk chunk : chunks) {
            for (int i = 0; i < speed; i++) {
                if (random.nextInt(48) == 0) {
                    ticker.tickIceAndSnow(chunk);
                }
            }
            final LevelChunkSection[] sections = chunk.getSections();
            for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
                final LevelChunkSection section = sections[sectionIndex];
                if (!section.isRandomlyTickingBlocks()) {
                    continue;
                }
                for (int i = 0; i < speed; i++) {
                    final int index = random.nextInt() & 4095;
                    if (index < section.moonrise$getTickingBlockList().size()) {
                        ticker.tickBlock(chunk, section, sectionIndex, section.moonrise$getTickingBlockList().getRaw(index) & 0xFFFF);
                    }
                }
            }
        }
    }

    private static void near(final String name, final double expected, final double actual, final double deviation) {
        assertTrue(Math.abs(expected - actual) <= 5.0 * deviation + 1.0E-9, () -> name + ": expected " + expected + " got " + actual + " deviation " + deviation);
    }

    private static void set(final LevelChunkSection section, final int location, final BlockState state) {
        section.setBlockState(location & 15, location >> 8, (location >> 4) & 15, state);
    }

    private LevelChunk[] chunks() {
        final LevelChunk[] chunks = new LevelChunk[LAYOUTS.length];
        for (int i = 0; i < chunks.length; i++) {
            chunks[i] = this.chunk(i, LAYOUTS[i]);
        }
        return chunks;
    }

    private LevelChunk chunk(final int x, final int[] layout) {
        final LevelChunkSection[] sections = new LevelChunkSection[4];
        for (int i = 0; i < sections.length; i++) {
            sections[i] = this.section(i < layout.length ? layout[i] : 0);
        }
        // without a level, only the fields that are used here (a mock is far too slow for this many calls)
        try {
            final LevelChunk chunk = (LevelChunk)ReflectionFactory.getReflectionFactory()
                .newConstructorForSerialization(LevelChunk.class, Object.class.getDeclaredConstructor()).newInstance();
            for (final Field field : ChunkAccess.class.getDeclaredFields()) {
                if (field.getName().equals("sections") || field.getName().equals("chunkPos")) {
                    field.setAccessible(true);
                    field.set(chunk, field.getName().equals("sections") ? sections : new ChunkPos(x, 0));
                }
            }
            return chunk;
        } catch (final ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private LevelChunkSection section(final int ticking) {
        final LevelChunkSection section = new LevelChunkSection(this.factory, null, null, 0);
        for (int i = 0; i < ticking; i++) {
            set(section, i, TICKING);
        }
        return section;
    }

    private record Ticker(ObjIntConsumer<LevelChunk> hit) implements RandomTickIndex.Ticker {
        @Override
        public void tickBlock(final LevelChunk chunk, final LevelChunkSection section, final int sectionIndex, final int location) {
            this.hit.accept(chunk, location);
        }

        @Override
        public void tickIceAndSnow(final LevelChunk chunk) {
        }

        @Override
        public void afterChunk() {
        }
    }

    private static final class Counter implements RandomTickIndex.Ticker {
        final int[] hits;
        final int[][] blocks;

        Counter(final LevelChunk[] chunks) {
            this.hits = new int[chunks.length * 5];
            this.blocks = new int[chunks.length][4096];
        }

        @Override
        public void tickBlock(final LevelChunk chunk, final LevelChunkSection section, final int sectionIndex, final int location) {
            final int x = chunk.getPos().x();
            this.hits[x * 5 + sectionIndex]++;
            this.blocks[x][location]++;
        }

        @Override
        public void tickIceAndSnow(final LevelChunk chunk) {
            this.hits[chunk.getPos().x() * 5 + 4]++;
        }

        @Override
        public void afterChunk() {
        }
    }
}
