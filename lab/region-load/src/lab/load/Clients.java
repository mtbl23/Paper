package lab.load;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;

/**
 * The client ends of the players' TCP connections: one thread that reads everything, looks at the packet ids and throws the rest away.
 * It has its own thread so that it does not compete with the server's packets for the server's network threads, and so that its CPU time
 * is reported apart. A client that reads too slowly fills the socket and the server has to wait, as with a real client.
 * It reads the bytes because a handler in the server's pipeline would switch off the servers' faster paths for unmodified pipelines.
 */
final class Clients implements Runnable {
    /** What a client must answer. Called on the client thread. */
    interface Answers {
        void keepAlive(long id);

        void position(int id, double x, double y, double z, float yRot, float xRot);

        void chunkBatchFinished();

        /** With load.verify: the connection ended; whether the last packet said why, and whether bytes were left over. */
        default void ended(boolean disconnectPacket, boolean leftOver) {
        }
    }

    /** Looks at every byte, see Verify. Called on the client thread with a whole frame: position to limit. */
    interface Frames {
        void frame(Object client, ByteBuffer frame);
    }

    private static final int AHEAD = 1024; // bytes decrypted at once
    final AtomicLong encryptedBytes = new AtomicLong(), decryptedBytes = new AtomicLong(), decryptNanos = new AtomicLong();
    private final Frames frames; // null: look at small packets only
    private long bufferAddress, rawAddress;
    private int limitDecrypted; // of the buffer that is being read

    private static final int SMALL = 256; // the packets of Answers are far below the compression threshold

    private static final class Client {
        final SocketChannel socket;
        final AtomicLong bytes, packets;
        final Answers answers;
        byte[] left = new byte[0]; // start of a frame whose end has not arrived
        int skip; // bytes of a big frame still to come
        final Decrypt decrypt; // null: not encrypted
        boolean disconnected; // the last frame was a disconnect message

        Client(final SocketChannel socket, final AtomicLong bytes, final AtomicLong packets, final Answers answers, final Decrypt decrypt) {
            this.decrypt = decrypt;
            this.socket = socket;
            this.bytes = bytes;
            this.packets = packets;
            this.answers = answers;
        }
    }

    private final Selector selector;
    private final ConcurrentLinkedQueue<Client> joining = new ConcurrentLinkedQueue<>();
    private int disconnect = -1, keepAlive = -1, position = -1, chunkBatchFinished = -1;

    Clients(final Frames frames) throws IOException {
        this.frames = frames;
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type == CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE) {
                this.keepAlive = id;
            } else if (type == CommonPacketTypes.CLIENTBOUND_DISCONNECT) {
                this.disconnect = id;
            } else if (type == GamePacketTypes.CLIENTBOUND_PLAYER_POSITION) {
                this.position = id;
            } else if (type == GamePacketTypes.CLIENTBOUND_CHUNK_BATCH_FINISHED) {
                this.chunkBatchFinished = id;
            }
        });
        if (this.keepAlive < 0 || this.position < 0 || this.chunkBatchFinished < 0 || this.disconnect < 0) {
            throw new IllegalStateException("packet ids not found");
        }
        this.selector = Selector.open();
        final Thread thread = new Thread(this, "load-clients");
        thread.setDaemon(true);
        thread.start();
    }

    private final ConcurrentLinkedQueue<Answers> leaving = new ConcurrentLinkedQueue<>();

    /** The client closes its connection, whatever is on the way. */
    void leave(final Answers answers) {
        this.leaving.add(answers);
        this.selector.wakeup();
    }

    /** The server must compress (any threshold of 256 or more) from the first packet on. */
    void connect(final InetSocketAddress server, final AtomicLong bytes, final AtomicLong packets, final Answers answers, final byte[] key) throws IOException {
        final SocketChannel socket = SocketChannel.open(server);
        socket.configureBlocking(false);
        this.joining.add(new Client(socket, bytes, packets, answers, key == null ? null : new Decrypt(key)));
        this.selector.wakeup();
    }

    @Override
    public void run() {
        // a frame can have 2 MB; without load.verify only the start of one is kept
        final ByteBuffer buffer = ByteBuffer.allocateDirect(this.frames == null ? (1 << 20) + 1024 : 5 << 20);
        final ByteBuffer raw = ByteBuffer.allocateDirect(1 << 20); // as it came, behind the 16 bytes before it
        this.bufferAddress = address(buffer);
        this.rawAddress = address(raw);
        try {
            while (true) {
                this.selector.select();
                for (Client c; (c = this.joining.poll()) != null;) {
                    c.socket.register(this.selector, SelectionKey.OP_READ, c);
                }
                for (Answers a; (a = this.leaving.poll()) != null;) {
                    for (final SelectionKey key : this.selector.keys()) {
                        if (((Client) key.attachment()).answers == a) {
                            key.cancel();
                            key.channel().close();
                        }
                    }
                }
                for (final var it = this.selector.selectedKeys().iterator(); it.hasNext();) {
                    final SelectionKey key = it.next();
                    it.remove();
                    if (!key.isValid()) {
                        continue;
                    }
                    final Client c = (Client) key.attachment();
                    int n;
                    try {
                        buffer.clear();
                        buffer.put(c.left);
                        final int kept = buffer.position();
                        if (c.decrypt == null) {
                            n = c.socket.read(buffer);
                        } else {
                            raw.clear().put(c.decrypt.before);
                            n = c.socket.read(raw);
                            buffer.position(kept + Math.max(n, 0));
                        }
                        if (n > 0) {
                            c.bytes.addAndGet(n);
                            buffer.flip();
                            if (c.decrypt != null) {
                                this.encryptedBytes.addAndGet(n);
                                raw.get(n, c.decrypt.before);
                                this.limitDecrypted = kept;
                            }
                            this.read(c, buffer, kept);
                        }
                    } catch (final IOException | RuntimeException e) {
                        System.out.println("load: client failed: " + e);
                        if (this.frames != null) {
                            e.printStackTrace();
                        }
                        n = -1;
                    }
                    if (n < 0) {
                        key.cancel();
                        c.answers.ended(c.disconnected, c.left.length > 0 || c.skip > 0);
                        c.socket.close(); // the monitor sees the lost player on the server's side
                    }
                }
            }
        } catch (final IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A frame is its length, the length before compression (0: not compressed), the packet id and the packet. */
    private void read(final Client c, final ByteBuffer in, final int kept) {
        long packets = 0L;
        while (true) {
            if (c.skip > 0) {
                final int n = Math.min(c.skip, in.remaining());
                in.position(in.position() + n);
                c.skip -= n;
            }
            final int start = in.position();
            this.need(c, in, kept, start + SMALL + 5); // the longest that is looked at
            if (!whole(in)) {
                keep(c, in, start, this, kept);
                break;
            }
            final int length = varInt(in);
            if (this.frames != null) {
                if (in.remaining() < length) {
                    keep(c, in, start, this, kept);
                    break;
                }
                final int end = in.position() + length;
                this.need(c, in, kept, end);
                this.frames.frame(c.answers, in.duplicate().limit(end));
            }
            if (length >= SMALL) {
                c.skip = length;
                packets++;
                continue;
            }
            if (in.remaining() < length) {
                keep(c, in, start, this, kept);
                break;
            }
            final int end = in.position() + length;
            packets++;
            if (varInt(in) == 0) {
                final int id = varInt(in);
                if (id == this.keepAlive) {
                    c.answers.keepAlive(in.getLong());
                } else if (id == this.position) {
                    final int teleport = varInt(in);
                    final double x = in.getDouble(), y = in.getDouble(), z = in.getDouble();
                    in.position(in.position() + 3 * Double.BYTES); // speed
                    c.answers.position(teleport, x, y, z, in.getFloat(), in.getFloat());
                } else if (id == this.chunkBatchFinished) {
                    c.answers.chunkBatchFinished();
                }
                c.disconnected = id == this.disconnect;
            } else {
                c.disconnected = false;
            }
            in.position(end);
        }
        c.packets.addAndGet(packets);
    }

    /** Decrypts up to there, and some more, if that was not done yet. */
    private void need(final Client c, final ByteBuffer in, final int kept, final int end) {
        if (c.decrypt == null || this.limitDecrypted >= Math.min(end, in.limit())) {
            return;
        }
        final int from = Math.max(this.limitDecrypted, in.position()), to = Math.min(in.limit(), Math.max(end, from + AHEAD));
        final long started = System.nanoTime();
        c.decrypt.decrypt(this.rawAddress + Decrypt.BEFORE + from - kept, this.bufferAddress + from, to - from);
        this.decryptNanos.addAndGet(System.nanoTime() - started);
        this.decryptedBytes.addAndGet(to - from);
        this.limitDecrypted = to;
    }

    private static long address(final ByteBuffer direct) {
        return java.lang.foreign.MemorySegment.ofBuffer(direct).address();
    }

    private static void keep(final Client c, final ByteBuffer in, final int start, final Clients clients, final int kept) {
        clients.need(c, in, kept, in.limit());
        c.left = new byte[in.limit() - start];
        in.get(start, c.left);
    }

    /** Whether a complete number starts here. */
    private static boolean whole(final ByteBuffer in) {
        for (int i = in.position(); i < in.limit(); i++) {
            if (in.get(i) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static int varInt(final ByteBuffer in) {
        int ret = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            final byte b = in.get();
            ret |= (b & 127) << shift;
            if (b >= 0) {
                return ret;
            }
        }
        throw new IllegalStateException("number too long");
    }
}
