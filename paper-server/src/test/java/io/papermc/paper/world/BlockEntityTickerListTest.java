package io.papermc.paper.world;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.caffeinemc.mods.lithium.common.block.entity.SleepingBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntityTickerList;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the same random script (tickers that sleep, wake, remove and add each other while they tick) against a walk over every entry and
 * against the walk over the awake entries, and compares every visit.
 */
@Normal
public class BlockEntityTickerListTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void sameVisitsAsFullWalk(final boolean foreignEdits) throws Exception {
        int visits = 0;
        int wokenAhead = 0;
        for (int seed = 0; seed < 80; seed++) {
            final Simulation full = new Simulation(new ArrayList<>(), seed, foreignEdits);
            final Simulation awake = new Simulation(new BlockEntityTickerList(), seed, foreignEdits);
            for (int tick = 0; tick < 60; tick++) {
                full.tick();
                awake.tick();
                assertEquals(full.log, awake.log, "seed " + seed + " tick " + tick);
                assertEquals(full.ids(), awake.ids(), "seed " + seed + " tick " + tick);
                visits += full.log.size();
                wokenAhead += full.wokenAhead;
            }
        }
        assertTrue(visits > 50_000, "visits " + visits);
        assertTrue(wokenAhead > 500, "woken ahead " + wokenAhead);
    }

    private static final class Simulation {
        private final Constructor<LevelChunk.RebindableTickingBlockEntityWrapper> constructor;
        private final List<TickingBlockEntity> tickers;
        private final BlockEntityTickerList awakeTickers;
        private final List<TickingBlockEntity> pending = new ArrayList<>();
        private final List<Entry> entries = new ArrayList<>();
        private final Map<TickingBlockEntity, Integer> idByTicker = new IdentityHashMap<>();
        private final Random random;
        private final boolean foreignEdits;
        private final int sleepWeight;
        private final List<Integer> log = new ArrayList<>();
        private int cursor;
        private int wokenAhead;

        private Simulation(final List<TickingBlockEntity> tickers, final int seed, final boolean foreignEdits) throws Exception {
            this.constructor = LevelChunk.RebindableTickingBlockEntityWrapper.class.getDeclaredConstructor(TickingBlockEntity.class);
            this.constructor.setAccessible(true);
            this.tickers = tickers;
            this.awakeTickers = tickers instanceof BlockEntityTickerList list ? list : null;
            this.random = new Random(seed);
            this.foreignEdits = foreignEdits;
            this.sleepWeight = 1 + this.random.nextInt(12);
            final int initial = this.random.nextInt(400);
            for (int i = 0; i < initial; i++) {
                tickers.add(this.create());
            }
        }

        private TickingBlockEntity create() {
            final Entry entry = new Entry(this, this.entries.size());
            this.entries.add(entry);
            if (this.random.nextInt(20) == 0) {
                this.idByTicker.put(entry, entry.id);
                return entry; // not every ticker is a wrapper
            }
            try {
                entry.wrapper = this.constructor.newInstance(entry);
            } catch (final ReflectiveOperationException ex) {
                throw new AssertionError(ex);
            }
            this.idByTicker.put(entry.wrapper, entry.id);
            if (this.random.nextBoolean()) {
                entry.sleep(); // before it is in the list
            }
            return entry.wrapper;
        }

        private List<Integer> ids() {
            final List<Integer> ids = new ArrayList<>();
            for (final TickingBlockEntity ticker : this.tickers) {
                ids.add(this.idByTicker.get(ticker));
            }
            return ids;
        }

        private void tick() {
            this.log.clear();
            this.wokenAhead = 0;
            this.cursor = Integer.MAX_VALUE;
            for (int i = this.random.nextInt(6); i > 0; i--) {
                this.act(); // the rest of the server tick
            }
            if (this.foreignEdits && this.random.nextInt(4) == 0) {
                this.foreignEdit();
            }
            this.tickers.addAll(this.pending);
            this.pending.clear();

            int[] removed = new int[0];
            for (int i = this.awakeTickers != null ? this.awakeTickers.nextAwake(0) : 0;
                 i < this.tickers.size();
                 i = this.awakeTickers != null ? this.awakeTickers.nextAwake(i + 1) : i + 1) {
                final TickingBlockEntity ticker = this.tickers.get(i);
                this.cursor = i;
                if (ticker instanceof LevelChunk.RebindableTickingBlockEntityWrapper wrapper && wrapper.isSleeping()) {
                    continue;
                }
                if (ticker.isRemoved()) {
                    this.log.add(-i - 1);
                    removed = java.util.Arrays.copyOf(removed, removed.length + 1);
                    removed[removed.length - 1] = i;
                } else {
                    this.log.add(i);
                    ticker.tick();
                }
            }
            if (removed.length != 0) {
                if (this.awakeTickers != null) {
                    this.awakeTickers.removeIndices(removed, removed.length);
                } else {
                    for (int i = removed.length - 1; i >= 0; i--) {
                        this.tickers.remove(removed[i]);
                    }
                }
            }
        }

        private void act() {
            if (this.entries.isEmpty()) {
                this.pending.add(this.create());
                return;
            }
            final Entry other = this.entries.get(this.random.nextInt(this.entries.size()));
            switch (this.random.nextInt(8)) {
                case 0 -> other.remove();
                case 1 -> this.pending.add(this.create());
                case 2, 3 -> other.sleep();
                default -> other.wake();
            }
        }

        // what a plugin could do to the public list
        private void foreignEdit() {
            if (this.tickers.size() < 2) {
                return;
            }
            final int index = this.random.nextInt(this.tickers.size());
            switch (this.random.nextInt(6)) {
                case 0 -> this.tickers.remove(index);
                case 1 -> this.tickers.add(index, this.create());
                case 2 -> this.tickers.set(index, this.create());
                case 3 -> Collections.swap(this.tickers, index, this.random.nextInt(this.tickers.size()));
                case 4 -> this.tickers.add(this.tickers.get(index)); // the same ticker twice
                default -> this.tickers.subList(index, Math.min(index + 5, this.tickers.size())).clear();
            }
        }
    }

    private static final class Entry implements TickingBlockEntity {
        private final Simulation simulation;
        private final int id;
        private LevelChunk.RebindableTickingBlockEntityWrapper wrapper;
        private boolean removed;

        private Entry(final Simulation simulation, final int id) {
            this.simulation = simulation;
            this.id = id;
        }

        private void sleep() {
            if (this.wrapper != null && !this.removed) {
                this.wrapper.rebind(SleepingBlockEntity.SLEEPING_BLOCK_ENTITY_TICKER);
            }
        }

        // also after the removal, like a removed hopper that is woken by a leftover listener
        private void wake() {
            if (this.wrapper != null) {
                if (this.wrapper.isSleeping() && this.simulation.cursor < this.simulation.tickers.indexOf(this.wrapper)) {
                    this.simulation.wokenAhead++;
                }
                this.wrapper.rebind(this);
            }
        }

        private void remove() {
            this.removed = true;
            this.wake(); // like the null ticker of a chunk: reports that it is removed
        }

        @Override
        public void tick() {
            for (int i = this.simulation.random.nextInt(3); i > 0; i--) {
                this.simulation.act();
            }
            if (this.simulation.foreignEdits && this.simulation.random.nextInt(300) == 0) {
                this.simulation.tickers.add(this.simulation.create());
            }
            if (this.simulation.random.nextInt(12) < this.simulation.sleepWeight) {
                this.sleep();
            }
        }

        @Override
        public boolean isRemoved() {
            return this.removed;
        }

        @Override
        public BlockPos getPos() {
            return BlockPos.ZERO;
        }

        @Override
        public String getType() {
            return "test";
        }
    }
}
