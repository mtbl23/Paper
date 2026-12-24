package lab.genhash;

import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Runs the generation steps itself, on the calling thread and in a fixed order, so the result cannot depend on scheduling. */
final class Driver {

    record Target(String name, ServerLevel level) {}
    record Site(String label, int x, int z) {}

    private static final int SIZE = Integer.getInteger("genhash.size", 6); // chunks per side that get light
    private static final int REPEAT = Integer.getInteger("genhash.repeat", 1);
    private static final com.sun.management.ThreadMXBean THREADS = (com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();

    private final Path out;
    private final Map<String, long[]> stages = new LinkedHashMap<>(); // cpu ns, allocated bytes, chunks

    Driver(final Path out) {
        this.out = out;
    }

    void run(final List<Target> targets) throws Exception {
        final Map<Target, List<Site>> sites = new LinkedHashMap<>();
        for (final Target target : targets) {
            sites.put(target, this.pickSites(target));
        }
        System.out.println("[genhash] sites picked");
        for (int round = 0; round < REPEAT; ++round) {
            this.stages.clear();
            int lines = 0;
            try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(this.out))) {
                for (final Target target : targets) {
                    for (final Site site : sites.get(target)) {
                        lines += this.generate(target, site, writer);
                    }
                    System.out.println("[genhash] done " + target.name);
                }
            }
            System.out.println("[genhash] round " + round + " finished, hash lines: " + lines);
            this.stages.forEach((stage, v) -> System.out.printf(
                "[genhash] stage %s %s chunks=%d cpu_us/chunk=%d alloc_kb/chunk=%d%n",
                stage.substring(0, stage.indexOf('/')), stage.substring(stage.indexOf('/') + 1), v[2], v[0] / 1000 / v[2], v[1] / 1024 / v[2]));
        }
        System.out.println("[genhash] OK");
    }

    /** Sites that each add a biome (then a structure) not seen before in this world. */
    private List<Site> pickSites(final Target target) {
        final ServerLevel level = target.level;
        final var generator = level.getChunkSource().getGenerator();
        final var state = level.getChunkSource().getGeneratorState();
        final var resolver = generator.getBiomeSource().createUncachedResolver(level.getChunkSource().randomState());
        final int maxBiomes = Integer.getInteger("genhash.biomes", 12);
        final int maxStructures = Integer.getInteger("genhash.structures", 12);
        final List<Site> ret = new ArrayList<>();
        ret.add(new Site("origin", -SIZE / 2, -SIZE / 2));

        final java.util.Set<String> seenBiomes = new TreeSet<>();
        for (int i = 1; i < 4000 && seenBiomes.size() < maxBiomes; ++i) {
            final double angle = i * 2.399963;
            final double radius = 40.0 * Math.sqrt(i) + 70.0;
            final int cx = (int)(Math.cos(angle) * radius);
            final int cz = (int)(Math.sin(angle) * radius);
            // the y of the sample alternates so that cave biomes count too
            final int y = (i % 3) == 0 ? -40 : 64;
            final Holder<Biome> biome = resolver.getNoiseBiome(QuartPos.fromSection(cx), QuartPos.fromBlock(y), QuartPos.fromSection(cz));
            if (seenBiomes.add(biome.getRegisteredName())) {
                ret.add(new Site(biome.getRegisteredName(), cx - SIZE / 2, cz - SIZE / 2));
            }
        }

        final java.util.Set<String> seenStructures = new TreeSet<>();
        for (final Holder<StructureSet> set : state.possibleStructureSets()) {
            final var placement = set.value().placement();
            int found = 0;
            int tried = 0;
            search:
            for (int r = 0; r < 160; ++r) {
                for (int dx = -r; dx <= r; ++dx) {
                    for (int dz = -r; dz <= r; dz += Math.abs(dx) == r || r == 0 ? 1 : 2 * r) {
                        final int cx = 500 + dx;
                        final int cz = -300 + dz;
                        if (!placement.isStructureChunk(state, cx, cz)) {
                            continue;
                        }
                        final ProtoChunk probe = this.newChunk(level, new ChunkPos(cx, cz));
                        generator.createStructures(level.registryAccess(), state, level.structureManager(), probe, level.getChunkSource().chunkMap.worldGenContext.structureManager(), level.dimension());
                        for (final var entry : probe.getAllStarts().entrySet()) {
                            final StructureStart start = entry.getValue();
                            final String name = String.valueOf(level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE).getKey(entry.getKey()));
                            if (start.isValid() && seenStructures.size() < maxStructures && seenStructures.add(name)) {
                                ret.add(new Site(name, cx - SIZE / 2, cz - SIZE / 2));
                                ++found;
                            }
                        }
                        if (found >= 2 || ++tried > 60) {
                            break search;
                        }
                    }
                }
            }
        }
        for (final Site site : ret) {
            System.out.println("[genhash] site " + target.name + " " + site);
        }
        return ret;
    }

    private ProtoChunk newChunk(final ServerLevel level, final ChunkPos pos) {
        return new ProtoChunk(pos, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
    }

    private int generate(final Target target, final Site site, final PrintWriter writer) throws Exception {
        final ServerLevel level = target.level;
        final Long2ObjectOpenHashMap<ProtoChunk> chunks = new Long2ObjectOpenHashMap<>();
        final Long2ObjectOpenHashMap<GenerationChunkHolder> holders = new Long2ObjectOpenHashMap<>();
        final int maxBorder = 11 + 1;
        this.forSquare(site, maxBorder, (x, z) -> {
            final ProtoChunk chunk = this.newChunk(level, new ChunkPos(x, z));
            chunks.put(ChunkPos.pack(x, z), chunk);
            holders.put(ChunkPos.pack(x, z), new FakeHolder(chunk));
        });

        this.step(target, site, ChunkStatus.STRUCTURE_STARTS, 12, chunks, holders);
        this.step(target, site, ChunkStatus.STRUCTURE_REFERENCES, 4, chunks, holders);
        this.step(target, site, ChunkStatus.BIOMES, 3, chunks, holders);
        this.step(target, site, ChunkStatus.TERRAIN, 2, chunks, holders);
        final int[] lines = new int[1];
        this.forSquare(site, 2, (x, z) -> {
            writer.println(target.name + " " + site.label + " terrain " + x + " " + z + " " + Hashes.of(level, chunks.get(ChunkPos.pack(x, z)), false));
            ++lines[0];
        });
        this.step(target, site, ChunkStatus.FEATURES, 1, chunks, holders);
        this.step(target, site, ChunkStatus.INITIALIZE_LIGHT, 1, chunks, holders);
        this.light(target, site, chunks);
        this.forSquare(site, 1, (x, z) -> {
            writer.println(target.name + " " + site.label + " final " + x + " " + z + " " + Hashes.of(level, chunks.get(ChunkPos.pack(x, z)), true));
            ++lines[0];
        });
        return lines[0];
    }

    private void step(final Target target, final Site site, final ChunkStatus status, final int border,
                      final Long2ObjectOpenHashMap<ProtoChunk> chunks, final Long2ObjectOpenHashMap<GenerationChunkHolder> holders) throws Exception {
        final var step = ChunkPyramid.GENERATION_PYRAMID.getStepTo(status);
        final int radius = Math.max(0, step.directDependencies().size() - 1);
        final var context = target.level.getChunkSource().chunkMap.worldGenContext;
        final long cpu = THREADS.getCurrentThreadCpuTime();
        final long alloc = THREADS.getCurrentThreadAllocatedBytes();
        final int[] count = new int[1];
        this.forSquare(site, border, (x, z) -> {
            final StaticCache2D<GenerationChunkHolder> cache = StaticCache2D.create(x, z, radius, (cx, cz) -> holders.get(ChunkPos.pack(cx, cz)));
            final ProtoChunk chunk = chunks.get(ChunkPos.pack(x, z));
            step.apply(context, cache, chunk).join();
            chunk.setPersistedStatus(status);
            ++count[0];
        });
        this.account(target, status.getName(), cpu, alloc, count[0]);
    }

    private void light(final Target target, final Site site, final Long2ObjectOpenHashMap<ProtoChunk> chunks) throws Exception {
        final ServerLevel level = target.level;
        final LightChunkGetter getter = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(final int x, final int z) {
                final ProtoChunk chunk = chunks.get(ChunkPos.pack(x, z));
                return chunk != null && chunk.getPersistedStatus().isOrAfter(ChunkStatus.INITIALIZE_LIGHT) ? chunk : null;
            }

            @Override
            public void onLightUpdate(final LightLayer layer, final SectionPos pos) {}

            @Override
            public BlockGetter getLevel() {
                return level;
            }
        };
        final StarLightInterface light = new StarLightInterface(getter, level.dimensionType().hasSkyLight(), true, level.getLightEngine());
        final long cpu = THREADS.getCurrentThreadCpuTime();
        final long alloc = THREADS.getCurrentThreadAllocatedBytes();
        final int[] count = new int[1];
        this.forSquare(site, 0, (x, z) -> {
            final ProtoChunk chunk = chunks.get(ChunkPos.pack(x, z));
            chunk.setLightCorrect(false);
            light.lightChunk(chunk, StarLightEngine.getEmptySectionsForChunk(chunk));
            chunk.setLightCorrect(true);
            chunk.setPersistedStatus(ChunkStatus.LIGHT);
            ++count[0];
        });
        this.account(target, "minecraft:light", cpu, alloc, count[0]);
    }

    private void account(final Target target, final String stage, final long cpu, final long alloc, final int chunks) {
        final long[] v = this.stages.computeIfAbsent(target.level.dimension().identifier().getPath().replaceAll("^gen_m?\\d+_", "") + "/" + stage, k -> new long[3]);
        v[0] += THREADS.getCurrentThreadCpuTime() - cpu;
        v[1] += THREADS.getCurrentThreadAllocatedBytes() - alloc;
        v[2] += chunks;
    }

    interface ChunkConsumer {
        void accept(int x, int z) throws Exception;
    }

    private void forSquare(final Site site, final int border, final ChunkConsumer consumer) throws Exception {
        for (int z = site.z - border; z < site.z + SIZE + border; ++z) {
            for (int x = site.x - border; x < site.x + SIZE + border; ++x) {
                consumer.accept(x, z);
            }
        }
    }

    private static final class FakeHolder extends GenerationChunkHolder {
        private final ProtoChunk chunk;

        private FakeHolder(final ProtoChunk chunk) {
            super(chunk.getPos());
            this.chunk = chunk;
        }

        @Override
        public ChunkAccess getChunkIfPresentUnchecked(final ChunkStatus status) {
            return this.chunk.getPersistedStatus().isOrAfter(status) ? this.chunk : null;
        }

        @Override
        public ChunkAccess getChunkIfPresent(final ChunkStatus status) {
            return this.getChunkIfPresentUnchecked(status);
        }

        @Override
        public ChunkAccess getLatestChunk() {
            return this.chunk;
        }

        @Override
        protected void addSaveDependency(final java.util.concurrent.CompletableFuture<?> sync) {}

        @Override
        public int getTicketLevel() {
            return 0;
        }

        @Override
        public int getQueueLevel() {
            return 0;
        }
    }
}
