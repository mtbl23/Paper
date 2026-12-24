package lab.chunkload;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Stream;
import lab.genhash.Hashes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

/**
 * Reads saved chunks on one thread in a fixed order and writes hashes of all of their state, so that two servers can be compared on
 * copies of one world. Three passes:
 * load: every chunk as it comes out of its saved tag, and again after it was saved and loaded once more, which has to be the same;
 * edges: the light after the check of the edges against the chunks which are there already, for chunks in a mixed order;
 * damaged: the same after some of the light was changed, so that the check has something to repair.
 * -Dchunkload.hash=<output> .hashChunks=1500 (for each dimension)
 */
final class LoadHash {
    private static final int CHUNKS = Integer.getInteger("chunkload.hashChunks", 1500);

    private LoadHash() {}

    static void run(final Path output) throws Exception {
        int lines = 0;
        int repaired = 0;
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(output))) {
            for (final World world : Bukkit.getWorlds()) {
                final ServerLevel level = ((CraftWorld)world).getHandle();
                final String name = world.getEnvironment().toString();
                final Map<Long, CompoundTag> tags = new HashMap<>();
                final List<Long> full = new ArrayList<>();
                for (final long key : saved(level)) {
                    final CompoundTag tag = copy(MoonriseRegionFileIO.loadData(level, (int)key, (int)(key >> 32), MoonriseRegionFileIO.RegionFileType.CHUNK_DATA,
                        ca.spottedleaf.concurrentutil.util.Priority.NORMAL));
                    final ChunkAccess chunk = load(level, key, tag);
                    final String first = Hashes.of(level, chunk, true);
                    final CompoundTag again = copy(SerializableChunkData.copyOf(level, chunk).write());
                    final String second = Hashes.of(level, load(level, key, again), true);
                    if (!withoutReferences(first, chunk).equals(withoutReferences(second, chunk))) {
                        throw new IllegalStateException("chunk " + (int)key + " " + (int)(key >> 32) + " changed when saved:\n" + first + "\n" + second);
                    }
                    writer.println("load " + name + " " + (int)key + " " + (int)(key >> 32) + " " + chunk.getPersistedStatus() + " " + first);
                    ++lines;
                    if (chunk.getPersistedStatus() == ChunkStatus.FULL && chunk.isLightCorrect()) {
                        full.add(key);
                        tags.put(key, tag);
                    }
                }
                java.util.Collections.shuffle(full, new Random(7L));
                final Map<Long, String> edges = edges(level, full, tags, false);
                final Map<Long, String> damaged = edges(level, full, tags, true);
                for (final long key : full) {
                    writer.println("edges " + name + " " + (int)key + " " + (int)(key >> 32) + " " + edges.get(key));
                    writer.println("damaged " + name + " " + (int)key + " " + (int)(key >> 32) + " " + damaged.get(key));
                    repaired += edges.get(key).equals(damaged.get(key)) ? 0 : 1;
                    lines += 2;
                }
            }
            System.out.println("[chunkload] hash lines: " + lines + ", chunks with other light after damage: " + repaired);
            System.out.println("[chunkload] OK");
        } catch (final Throwable ex) {
            ex.printStackTrace();
        }
        Bukkit.shutdown();
    }

    private static ChunkAccess load(final ServerLevel level, final long key, final CompoundTag tag) {
        final ProtoChunk chunk = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag)
            .read(level, level.getPoiManager(), level.getChunkSource().chunkMap.storageInfo(), new ChunkPos((int)key, (int)(key >> 32)));
        return chunk instanceof ImposterProtoChunk imposter ? imposter.getWrapped() : chunk;
    }

    /** Through the bytes, as on disk. */
    private static CompoundTag copy(final CompoundTag tag) throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.write(tag, new DataOutputStream(bytes));
        return sortReferences(NbtIo.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
    }

    /** With several references the order after loading is the one of a hash set, and so is the one in the saved tag. */
    private static String withoutReferences(final String hashes, final ChunkAccess chunk) {
        return chunk.getAllReferences().values().stream().allMatch(set -> set.size() < 2) ? hashes
            : hashes.replaceAll("(structures|saved)=\\w+ ", "");
    }

    /** They are a hash set, which is saved in any order. */
    private static CompoundTag sortReferences(final CompoundTag tag) {
        final CompoundTag references = tag.getCompoundOrEmpty("structures").getCompoundOrEmpty("References");
        for (final String key : List.copyOf(references.keySet())) {
            final long[] sorted = references.getLongArray(key).orElseThrow().clone();
            java.util.Arrays.sort(sorted);
            references.putLongArray(key, sorted);
        }
        return tag;
    }

    private static Map<Long, String> edges(final ServerLevel level, final List<Long> keys, final Map<Long, CompoundTag> tags, final boolean damage) throws Exception {
        final Map<Long, ChunkAccess> chunks = new HashMap<>();
        final LightChunkGetter getter = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(final int x, final int z) {
                return chunks.get(key(x, z));
            }

            @Override
            public BlockGetter getLevel() {
                return level;
            }
        };
        final StarLightInterface light = new StarLightInterface(getter, level.dimensionType().hasSkyLight(), true, level.getLightEngine());
        final Random random = new Random(11L);
        for (final long key : keys) {
            final ChunkAccess chunk = load(level, key, tags.get(key));
            if (damage) {
                damage(chunk.starlight$getSkyNibbles(), random);
                damage(chunk.starlight$getBlockNibbles(), random);
            }
            chunks.put(key, chunk);
            light.forceLoadInChunk(chunk, StarLightEngine.getEmptySectionsForChunk(chunk));
            light.checkChunkEdges((int)key, (int)(key >> 32));
        }
        final Map<Long, String> ret = new HashMap<>();
        for (final long key : keys) {
            final String all = Hashes.of(level, chunks.get(key), true);
            ret.put(key, all.substring(all.indexOf("light="), all.indexOf("entities=")));
        }
        return ret;
    }

    private static void damage(final SWMRNibbleArray[] nibbles, final Random random) {
        for (final SWMRNibbleArray nibble : nibbles) {
            if (nibble == null || !nibble.isInitialisedUpdating() || random.nextInt(4) != 0) {
                continue;
            }
            for (int i = 0; i < 12; ++i) {
                final int along = random.nextInt(16);
                final int y = random.nextInt(16) << 8;
                final int side = random.nextBoolean() ? 15 : 0;
                nibble.set(y | (random.nextBoolean() ? along << 4 | side : side << 4 | along), random.nextInt(16));
            }
            nibble.updateVisible();
        }
    }

    private static long key(final int x, final int z) {
        return x & 0xFFFFFFFFL | (long)z << 32;
    }

    /** Whole areas, so that most chunks have loaded neighbours. */
    private static List<Long> saved(final ServerLevel level) throws Exception {
        final TreeSet<Path> files = new TreeSet<>();
        final Path folder = level.getWorld().getWorldFolder().toPath().resolve("region");
        try (Stream<Path> stream = Files.list(folder)) {
            stream.filter(path -> path.toString().endsWith(".mca")).forEach(files::add);
        }
        final List<Long> ret = new ArrayList<>();
        for (final Path file : files) {
            final String[] name = file.getFileName().toString().split("\\.");
            if (Files.size(file) < 8192L) {
                continue;
            }
            try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file)))) {
                for (int i = 0; i < 1024; ++i) {
                    if (in.readInt() != 0) {
                        final int x = (Integer.parseInt(name[1]) << 5) + (i & 31);
                        final int z = (Integer.parseInt(name[2]) << 5) + (i >> 5);
                        ret.add(key(x, z));
                    }
                }
            }
            if (ret.size() >= CHUNKS) {
                break;
            }
        }
        return ret;
    }
}
