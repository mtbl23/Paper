package lab.load;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToIntFunction;
import java.util.zip.Inflater;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;

/**
 * load.verify=true: every client does what a real one does with its stream. Each frame is unpacked and its packet decoded with the server's own
 * codecs, to the last byte. The contents of chunk packets are noted, to compare runs with each other. Too slow for measurements.
 * Runs on the client thread.
 */
final class Verify implements Clients.Frames {
    private final StreamCodec<ByteBuf, ? extends Packet<?>> codec;
    private final ToIntFunction<Object> dimension;
    private final Inflater inflater = new Inflater();
    private final Map<String, Map<String, Integer>> chunks = new TreeMap<>(); // place -> contents and how many clients got them, in order of arrival
    private final Map<Class<?>, Integer> kinds = new java.util.HashMap<>();
    private static final String DUMP = System.getProperty("load.verify.dump"); // a folder: the first chunk packets, to look at a difference
    private long frames, bytes;

    Verify(final StreamCodec<ByteBuf, ? extends Packet<?>> codec, final ToIntFunction<Object> dimension) {
        this.codec = codec;
        this.dimension = dimension;
    }

    @Override
    public synchronized void frame(final Object client, final ByteBuffer frame) {
        final ByteBuf in = Unpooled.wrappedBuffer(frame);
        final int unpacked = VarInt.read(in);
        final byte[] bytes;
        if (unpacked == 0) {
            bytes = new byte[in.readableBytes()];
            in.readBytes(bytes);
        } else {
            bytes = new byte[unpacked];
            final byte[] packed = new byte[in.readableBytes()];
            in.readBytes(packed);
            this.inflater.reset();
            this.inflater.setInput(packed);
            try {
                if (this.inflater.inflate(bytes) != unpacked || this.inflater.inflate(new byte[1]) != 0 || !this.inflater.finished()) {
                    throw new IllegalStateException("a packet has another size than it says");
                }
            } catch (final java.util.zip.DataFormatException ex) {
                throw new IllegalStateException(ex);
            }
        }
        final ByteBuf body = Unpooled.wrappedBuffer(bytes);
        final Packet<?> packet = this.codec.decode(body);
        if (body.isReadable()) {
            throw new IllegalStateException(body.readableBytes() + " bytes too many in " + packet.getClass());
        }
        this.frames++;
        this.bytes += bytes.length;
        this.kinds.merge(packet.getClass(), 1, Integer::sum);
        if (packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
            try {
                if (DUMP != null && this.chunks.size() < 300) {
                    Files.write(Path.of(DUMP, this.dimension.applyAsInt(client) + "_" + chunk.x() + "_" + chunk.z() + "_" + System.nanoTime()), bytes);
                }
                final String hash = contents(bytes, chunk.lightData());
                this.chunks.computeIfAbsent(this.dimension.applyAsInt(client) + "," + chunk.x() + "," + chunk.z(), key -> new LinkedHashMap<>()).merge(hash, 1, Integer::sum);
            } catch (final IOException | java.security.NoSuchAlgorithmException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    /**
     * Heightmaps, blocks, biomes and light of a chunk. The order of the heightmaps and of the palettes says nothing and differs from start to
     * start, so it does not count here. Block entities are left out: a spawner counts down in them.
     */
    private static String contents(final byte[] packet, final ClientboundLightUpdatePacketData light) throws java.security.NoSuchAlgorithmException {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final ByteBuf in = Unpooled.wrappedBuffer(packet);
        VarInt.read(in); // id
        in.skipBytes(2 * Integer.BYTES); // x, z
        final Map<Integer, byte[]> maps = new TreeMap<>();
        for (int left = VarInt.read(in); left > 0; left--) {
            final int type = VarInt.read(in);
            final byte[] map = new byte[VarInt.read(in) * Long.BYTES];
            in.readBytes(map);
            maps.put(type, map);
        }
        maps.values().forEach(digest::update);
        final int size = VarInt.read(in);
        final ByteBuf sections = in.readSlice(size);
        while (sections.isReadable()) {
            digest.update(ByteBuffer.allocate(4).putInt(0, sections.readInt())); // blocks and fluids that count
            container(sections, 4096, 8, digest);
            container(sections, 64, 3, digest);
        }
        light.skyUpdates().forEach(digest::update);
        light.blockUpdates().forEach(digest::update);
        digest.update((light.skyYMask() + " " + light.blockYMask() + " " + light.emptySkyYMask() + " " + light.emptyBlockYMask()).getBytes());
        return HexFormat.of().formatHex(digest.digest(), 0, 12);
    }

    /** The value of each place. */
    private static void container(final ByteBuf in, final int places, final int paletteBits, final MessageDigest digest) {
        final int bits = in.readUnsignedByte();
        final int[] palette = bits > paletteBits ? null : new int[bits == 0 ? 1 : VarInt.read(in)];
        for (int i = 0; palette != null && i < palette.length; i++) {
            palette[i] = VarInt.read(in);
        }
        final ByteBuffer values = ByteBuffer.allocate(places * Integer.BYTES);
        if (bits == 0) {
            while (values.hasRemaining()) {
                values.putInt(palette[0]);
            }
        } else {
            while (values.hasRemaining()) {
                long word = in.readLong();
                for (int left = 64 / bits; left > 0 && values.hasRemaining(); left--, word >>>= bits) {
                    final int value = (int)(word & (1L << bits) - 1);
                    values.putInt(palette == null ? value : palette[value]);
                }
            }
        }
        digest.update(values.flip());
    }

    /** Writes chunks.csv: dimension, x, z, then contents=count for each version of the chunk that was sent. */
    synchronized String report(final Path out) throws IOException {
        final StringBuilder all = new StringBuilder();
        this.chunks.forEach((place, contents) -> {
            all.append(place);
            contents.forEach((hash, count) -> all.append(',').append(hash).append('=').append(count));
            all.append('\n');
        });
        Files.writeString(out.resolve("chunks.csv"), all);
        return "verified_frames " + this.frames + "\nverified_bytes " + this.bytes + "\nverified_kinds_of_packets " + this.kinds.size() + "\nverified_chunks "
            + this.chunks.size() + "\nverified_chunk_packets " + this.chunks.values().stream().flatMap(m -> m.values().stream()).mapToInt(Integer::intValue).sum() + "\n";
    }
}
