package lab.load;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The client ends of the players' TCP connections: one thread that reads everything and throws it away. It has its own thread so that it
 * does not compete with the server's packets for the server's network threads, and so that its CPU time is reported apart.
 * A client that reads too slowly fills the socket and the server has to wait, as with a real client.
 */
final class Clients implements Runnable {
    private record Joining(SocketChannel socket, AtomicLong bytes) {}

    private final Selector selector;
    private final ConcurrentLinkedQueue<Joining> joining = new ConcurrentLinkedQueue<>();

    Clients() throws IOException {
        this.selector = Selector.open();
        final Thread thread = new Thread(this, "load-clients");
        thread.setDaemon(true);
        thread.start();
    }

    void connect(final InetSocketAddress server, final AtomicLong bytes) throws IOException {
        final SocketChannel socket = SocketChannel.open(server);
        socket.configureBlocking(false);
        this.joining.add(new Joining(socket, bytes));
        this.selector.wakeup();
    }

    @Override
    public void run() {
        final ByteBuffer buffer = ByteBuffer.allocateDirect(1 << 20);
        try {
            while (true) {
                this.selector.select();
                for (Joining j; (j = this.joining.poll()) != null;) {
                    j.socket.register(this.selector, SelectionKey.OP_READ, j.bytes);
                }
                for (final var it = this.selector.selectedKeys().iterator(); it.hasNext();) {
                    final SelectionKey key = it.next();
                    it.remove();
                    int n;
                    try {
                        buffer.clear();
                        n = ((SocketChannel) key.channel()).read(buffer);
                    } catch (final IOException e) {
                        n = -1;
                    }
                    if (n < 0) {
                        key.cancel();
                        key.channel().close(); // the monitor sees the lost player on the server's side
                    } else {
                        ((AtomicLong) key.attachment()).addAndGet(n);
                    }
                }
            }
        } catch (final IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
