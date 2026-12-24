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
    }

    private static final int SMALL = 256; // the packets of Answers are far below the compression threshold

    private static final class Client {
        final SocketChannel socket;
        final AtomicLong bytes, packets;
        final Answers answers;
        byte[] left = new byte[0]; // start of a frame whose end has not arrived
        int skip; // bytes of a big frame still to come

        Client(final SocketChannel socket, final AtomicLong bytes, final AtomicLong packets, final Answers answers) {
            this.socket = socket;
            this.bytes = bytes;
            this.packets = packets;
            this.answers = answers;
        }
    }

    private final Selector selector;
    private final ConcurrentLinkedQueue<Client> joining = new ConcurrentLinkedQueue<>();
    private int keepAlive = -1, position = -1, chunkBatchFinished = -1;

    Clients() throws IOException {
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type == CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE) {
                this.keepAlive = id;
            } else if (type == GamePacketTypes.CLIENTBOUND_PLAYER_POSITION) {
                this.position = id;
            } else if (type == GamePacketTypes.CLIENTBOUND_CHUNK_BATCH_FINISHED) {
                this.chunkBatchFinished = id;
            }
        });
        if (this.keepAlive < 0 || this.position < 0 || this.chunkBatchFinished < 0) {
            throw new IllegalStateException("packet ids not found");
        }
        this.selector = Selector.open();
        final Thread thread = new Thread(this, "load-clients");
        thread.setDaemon(true);
        thread.start();
    }

    /** The server must compress (any threshold of 256 or more) from the first packet on. */
    void connect(final InetSocketAddress server, final AtomicLong bytes, final AtomicLong packets, final Answers answers) throws IOException {
        final SocketChannel socket = SocketChannel.open(server);
        socket.configureBlocking(false);
        this.joining.add(new Client(socket, bytes, packets, answers));
        this.selector.wakeup();
    }

    @Override
    public void run() {
        final ByteBuffer buffer = ByteBuffer.allocateDirect(1 << 20);
        try {
            while (true) {
                this.selector.select();
                for (Client c; (c = this.joining.poll()) != null;) {
                    c.socket.register(this.selector, SelectionKey.OP_READ, c);
                }
                for (final var it = this.selector.selectedKeys().iterator(); it.hasNext();) {
                    final SelectionKey key = it.next();
                    it.remove();
                    final Client c = (Client) key.attachment();
                    int n;
                    try {
                        buffer.clear();
                        buffer.put(c.left);
                        n = c.socket.read(buffer);
                        if (n > 0) {
                            c.bytes.addAndGet(n);
                            buffer.flip();
                            this.read(c, buffer);
                        }
                    } catch (final IOException | RuntimeException e) {
                        System.out.println("load: client failed: " + e);
                        n = -1;
                    }
                    if (n < 0) {
                        key.cancel();
                        c.socket.close(); // the monitor sees the lost player on the server's side
                    }
                }
            }
        } catch (final IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A frame is its length, the length before compression (0: not compressed), the packet id and the packet. */
    private void read(final Client c, final ByteBuffer in) {
        long packets = 0L;
        while (true) {
            if (c.skip > 0) {
                final int n = Math.min(c.skip, in.remaining());
                in.position(in.position() + n);
                c.skip -= n;
            }
            final int start = in.position();
            if (!whole(in)) {
                keep(c, in, start);
                break;
            }
            final int length = varInt(in);
            if (length >= SMALL) {
                c.skip = length;
                packets++;
                continue;
            }
            if (in.remaining() < length) {
                keep(c, in, start);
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
            }
            in.position(end);
        }
        c.packets.addAndGet(packets);
    }

    private static void keep(final Client c, final ByteBuffer in, final int start) {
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
