package lab.genhash;

import io.netty.buffer.Unpooled;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.TreeSet;

/** One short hash per part of the chunk, so a mismatch names what differs. */
public final class Hashes {

    private interface Part {
        void write(DataOutputStream out) throws Exception;
    }

    private static final Field[] COUNTERS = Arrays.stream(new String[] {
        "nonEmptyBlockCount", "fluidCount", "tickingBlockCount", "tickingFluidCount", "specialCollidingBlocks"
    }).map(Hashes::field).toArray(Field[]::new);

    private static Field field(final String name) {
        try {
            final Field field = LevelChunkSection.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (final ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    public static String of(final ServerLevel level, final ChunkAccess chunk, final boolean lit) throws Exception {
        final StringBuilder ret = new StringBuilder();
        add(ret, "blocks", out -> {
            for (final LevelChunkSection section : chunk.getSections()) {
                for (int i = 0; i < 4096; ++i) {
                    out.writeInt(Block.BLOCK_STATE_REGISTRY.getId(section.getBlockState(i & 15, i >> 8, (i >> 4) & 15)));
                }
            }
        });
        add(ret, "biomes", out -> {
            for (final LevelChunkSection section : chunk.getSections()) {
                for (int i = 0; i < 64; ++i) {
                    out.writeUTF(section.getNoiseBiome(i & 3, i >> 4, (i >> 2) & 3).getRegisteredName());
                }
            }
        });
        // exact bytes a client gets, so the palette order counts
        add(ret, "wire", out -> {
            for (final LevelChunkSection section : chunk.getSections()) {
                final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
                section.write(buf, null, 0);
                out.write(buf.array(), 0, buf.writerIndex());
            }
        });
        add(ret, "counters", out -> {
            for (final LevelChunkSection section : chunk.getSections()) {
                for (final Field field : COUNTERS) {
                    out.writeShort(field.getShort(section));
                }
                final var ticking = section.moonrise$getTickingBlockList();
                out.writeInt(ticking.size());
                for (int i = 0; i < ticking.size(); ++i) {
                    out.writeShort(ticking.getRaw(i));
                }
                checkCounters(chunk, section);
            }
        });
        add(ret, "heights", out -> {
            for (final var type : net.minecraft.world.level.levelgen.Heightmap.Types.values()) {
                if (chunk.hasPrimedHeightmap(type)) {
                    out.writeUTF(type.getSerializationKey());
                    for (final long l : chunk.getOrCreateHeightmapUnprimed(type).getRawData()) {
                        out.writeLong(l);
                    }
                }
            }
        });
        final CompoundTag tag = SerializableChunkData.copyOf(level, chunk).write();
        tag.remove("LastUpdate");
        tag.remove("InhabitedTime");
        add(ret, "structures", out -> write(out, tag.get("structures")));
        if (lit) {
            add(ret, "light", out -> {
                for (final Tag section : tag.getListOrEmpty("sections")) {
                    final CompoundTag compound = (CompoundTag)section;
                    out.writeInt(compound.getByteOr("Y", (byte)0));
                    for (final String key : new TreeSet<>(compound.keySet())) {
                        if (!key.equals("block_states") && !key.equals("biomes")) {
                            out.writeUTF(key);
                            write(out, compound.get(key));
                        }
                    }
                }
            });
        }
        // spawned entities carry random UUIDs and rolls, so only what and where
        final Tag entities = tag.remove("entities");
        add(ret, "entities", out -> {
            if (entities instanceof ListTag list) {
                for (final Tag entity : list) {
                    out.writeUTF(((CompoundTag)entity).getStringOr("id", ""));
                    write(out, ((CompoundTag)entity).get("Pos"));
                }
            }
        });
        // everything that is saved: also block entities, post processing marks, scheduled ticks
        add(ret, "saved", out -> write(out, tag));
        return ret.toString();
    }

    private static void checkCounters(final ChunkAccess chunk, final LevelChunkSection section) {
        int random = 0;
        int special = 0;
        int nonAir = 0;
        for (int i = 0; i < 4096; ++i) {
            final BlockState state = section.getBlockState(i & 15, i >> 8, (i >> 4) & 15);
            random += state.isRandomlyTicking() ? 1 : 0;
            nonAir += state.isAir() ? 0 : 1;
            special += ca.spottedleaf.moonrise.patches.collisions.CollisionUtil.isSpecialCollidingBlock(state) ? 1 : 0;
        }
        try {
            if (section.moonrise$getTickingBlockList().size() != random || COUNTERS[0].getShort(section) != nonAir || COUNTERS[4].getShort(section) != special) {
                throw new IllegalStateException("section counters do not match the blocks in " + chunk.getPos());
            }
        } catch (final IllegalAccessException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void add(final StringBuilder ret, final String name, final Part part) throws Exception {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest), 1 << 16))) {
            part.write(out);
        }
        ret.append(name).append('=').append(HexFormat.of().formatHex(digest.digest(), 0, 8)).append(' ');
    }

    /** Compound keys sorted: map order is not part of the result. */
    private static void write(final DataOutputStream out, final Tag tag) throws IOException {
        if (tag == null) {
            out.writeByte(-1);
            return;
        }
        out.writeByte(tag.getId());
        switch (tag) {
            case CompoundTag compound -> {
                for (final String key : new TreeSet<>(compound.keySet())) {
                    out.writeUTF(key);
                    write(out, compound.get(key));
                }
                out.writeByte(0);
            }
            case ListTag list -> {
                out.writeInt(list.size());
                for (final Tag element : list) {
                    write(out, element);
                }
            }
            case ByteArrayTag array -> out.write(array.getAsByteArray());
            case IntArrayTag array -> {
                for (final int i : array.getAsIntArray()) {
                    out.writeInt(i);
                }
            }
            case LongArrayTag array -> {
                for (final long l : array.getAsLongArray()) {
                    out.writeLong(l);
                }
            }
            default -> tag.write(out);
        }
    }
}
