package io.papermc.paper.network;

import com.velocitypowered.natives.encryption.VelocityCipher;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelPromise;
import io.netty.channel.PendingWriteQueue;
import io.netty.channel.SingleThreadEventLoop;
import io.netty.handler.codec.EncoderException;
import io.netty.util.concurrent.FastThreadLocal;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What waits to be encrypted for one connection. The buffers of all connections of an event loop are encrypted together, at the latest when the
 * loop has run the tasks of the current turn, and earlier when a flush finds much waiting. Then they go on to the socket, connection by connection.
 * <p>
 * The connection sees the same as with a cipher that encrypts at once: the order of its bytes is that of the writes. What waits counts as unsent
 * ({@code Channel#isWritable}). Before the channel is closed or the handler removed, everything that waits is encrypted and passed on. Nothing
 * waits when another handler could see the bytes after this one, when the channel is closed, or when there is no event loop that knows turns.
 * <p>
 * Only used on the event loop of the connection.
 */
public final class CipherQueue {
    private static final Logger LOGGER = LoggerFactory.getLogger(CipherQueue.class);

    private final CipherLanes.Stream cipher;
    private final ChannelHandlerContext ctx;
    private final PendingWriteQueue waiting;
    private final ArrayDeque<Ready> ready = new ArrayDeque<>(); // encrypted
    private boolean flush; // asked for since the last one that was passed on
    private int bytes; // waiting
    private @Nullable Batch batch; // of the event loop
    private boolean listed; // in the batch

    private CipherQueue(final CipherLanes.Stream cipher, final ChannelHandlerContext ctx) {
        this.cipher = cipher;
        this.ctx = ctx;
        this.waiting = new PendingWriteQueue(ctx);
    }

    /** For a handler that was just added. Null when the cipher is another one, or a plugin replaced the channel. */
    public static @Nullable CipherQueue of(final VelocityCipher cipher, final ChannelHandlerContext ctx) {
        return cipher instanceof CipherLanes.Stream stream && ctx.channel().getClass().getName().startsWith("io.netty.channel.") ? new CipherQueue(stream, ctx) : null;
    }

    public void write(final Object msg, final ChannelPromise promise) {
        if (msg instanceof ByteBuf buffer && this.isLast() && this.ctx.channel().isOpen() && (this.listed || this.list())) { // after the end it fails at once
            final int length = buffer.readableBytes();
            this.waiting.add(buffer, promise);
            this.bytes += length;
            this.batch.bytes += length;
            return;
        }
        if (!promise.setUncancellable()) { // as in take
            io.netty.util.ReferenceCountUtil.release(msg);
            return;
        }
        this.encrypt(); // what waits comes first, and no listener may run before this message has its place
        this.ready(msg instanceof ByteBuf buffer ? this.encryptNow(buffer) : msg, promise, this.ctx); // others as MessageToMessageEncoder does
        this.passOn();
    }

    private Object encryptNow(ByteBuf buffer) {
        try {
            buffer = this.own(buffer);
            this.cipher.process(buffer);
            return buffer;
        } catch (final Throwable ex) {
            buffer.release();
            return ex;
        }
    }

    private void ready(final Object bytes, final ChannelPromise promise, final @Nullable ChannelHandlerContext from) {
        this.ready.add(new Ready(bytes, promise, from));
    }

    /**
     * @param message a throwable if it could not be encrypted
     * @param from null for what has waited: it then goes on from the first handler, so past all that are between here and the socket. They would only
     *     pass it on, and one that was added since the write, or that took the place of this one, must not get it.
     */
    private record Ready(Object message, ChannelPromise promise, @Nullable ChannelHandlerContext from) {
    }

    public void flush() {
        if (this.waiting.isEmpty() && this.ready.isEmpty()) {
            this.ctx.flush();
            return;
        }
        this.flush = true;
        if (this.listed) {
            this.batch.flushAsked();
        }
    }

    /** Everything that waits goes on now. */
    public void finish() {
        do {
            this.encrypt();
            this.passOn();
        } while (!this.waiting.isEmpty()); // listeners may have written
    }

    private void encrypt() {
        if (!this.waiting.isEmpty()) {
            Batch.current().encrypt(this);
        }
    }

    /** The channel leaves the event loop. */
    public void leave() {
        this.finish();
        if (this.batch != null) {
            this.batch.forget(this);
            this.batch = null;
        }
    }

    private boolean list() {
        if (!(this.ctx.executor() instanceof SingleThreadEventLoop loop) || loop != this.ctx.channel().eventLoop()) {
            return false;
        }
        if (this.batch == null) {
            this.batch = Batch.current();
        }
        return this.batch.list(this, loop);
    }

    /** Whether the bytes go from here to the socket without passing a handler that is not the server's. */
    private boolean isLast() {
        if (PREVIOUS == null) {
            for (final Map.Entry<String, ChannelHandler> entry : this.ctx.pipeline()) {
                if (entry.getValue() == this.ctx.handler()) {
                    return true;
                }
                if (!passesOn(entry.getValue())) {
                    return false;
                }
            }
            return false;
        }
        Object at = (Object)PREVIOUS.getVolatile((Object)this.ctx);
        for (Object next; (next = (Object)PREVIOUS.getVolatile(at)) != null; at = next) { // the last one is netty's own, for the socket
            if (!passesOn(((ChannelHandlerContext)at).handler())) {
                return false;
            }
        }
        return true;
    }

    /** False when the handler may look at outgoing bytes. */
    private static boolean passesOn(final ChannelHandler handler) {
        if (!(handler instanceof ChannelOutboundHandler)) {
            return true;
        }
        final Class<?> type = handler.getClass();
        return type == io.netty.handler.flush.FlushConsolidationHandler.class || type == io.netty.handler.timeout.ReadTimeoutHandler.class
            || type == io.netty.handler.flow.FlowControlHandler.class;
    }

    // asked for each write; the iterator of the pipeline copies it into a map every time
    private static final @Nullable VarHandle PREVIOUS = previous();

    private static @Nullable VarHandle previous() {
        try {
            final Class<?> type = Class.forName("io.netty.channel.AbstractChannelHandlerContext", false, ChannelHandlerContext.class.getClassLoader());
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, "prev", type);
        } catch (final ReflectiveOperationException | RuntimeException ex) {
            return null;
        }
    }

    /** Moves what waits to {@link #ready} and adds the rows for it, which have to be encrypted before anything else happens. Calls no listeners. */
    private void take(final Batch batch) {
        this.bytes = 0;
        for (Object msg; (msg = this.waiting.current()) != null;) {
            ByteBuf buffer = ((ByteBuf)msg).retain();
            final ChannelPromise promise = this.waiting.remove(); // releases it once
            if (!promise.setUncancellable()) {
                buffer.release(); // cancelled before it was encrypted, so the stream goes on without it
                continue;
            }
            Object next;
            try {
                buffer = this.own(buffer);
                batch.row(this.cipher, buffer);
                next = buffer;
            } catch (final Throwable ex) {
                buffer.release();
                next = ex;
            }
            this.ready(next, promise, null);
        }
    }

    /**
     * The buffer itself if nobody else can read it, else a copy. The server's own handlers make a new direct buffer for each connection, and the
     * frames that players share are arrays which are copied into one, so a copy is made only for what a plugin wrote.
     */
    private ByteBuf own(final ByteBuf buffer) {
        if (buffer.hasMemoryAddress() && !buffer.isReadOnly() && buffer.refCnt() == 1 && !isView(buffer)) {
            return buffer;
        }
        final ByteBuf copy = this.ctx.alloc().directBuffer(Math.max(1, buffer.readableBytes()));
        try {
            copy.writeBytes(buffer, buffer.readerIndex(), buffer.readableBytes());
        } catch (final Throwable ex) {
            copy.release();
            throw ex;
        }
        buffer.release();
        return copy;
    }

    /** Slices and duplicates may have a reference count of their own. The wrappers of the leak detector are no views. */
    private static boolean isView(final ByteBuf buffer) {
        final ByteBuf inner = buffer.unwrap();
        return inner != null && (inner.unwrap() != null || !LEAK_AWARE.get(buffer.getClass()));
    }

    private static final ClassValue<Boolean> LEAK_AWARE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return type.getName().equals("io.netty.buffer.SimpleLeakAwareByteBuf") || type.getName().equals("io.netty.buffer.AdvancedLeakAwareByteBuf");
        }
    };

    /** Writes what is encrypted. Listeners may run in here and come back to this queue, also to close or remove it. */
    private void passOn() {
        for (Ready next; (next = this.ready.poll()) != null;) {
            if (next.message instanceof final Throwable cause) {
                next.promise.tryFailure(new EncoderException(cause)); // as when a handler throws
                continue;
            }
            try {
                final ChannelHandlerContext first = next.from == null ? this.ctx.pipeline().firstContext() : next.from;
                (first == null ? this.ctx : first).write(next.message, next.promise);
            } catch (final Throwable ex) {
                next.promise.tryFailure(new EncoderException(ex));
            }
        }
        if (this.flush) {
            this.flush = !this.waiting.isEmpty(); // written by a listener just now
            this.ctx.flush();
        }
    }

    /** All connections of one event loop. */
    private static final class Batch implements Runnable {
        private static final FastThreadLocal<Batch> CURRENT = new FastThreadLocal<>() {
            @Override
            protected Batch initialValue() {
                return new Batch();
            }
        };
        // A flush does not wait for the end of the turn when this much waits. It keeps the delay short when a turn is long; more would not be faster.
        private static final int MAX_BYTES = Integer.getInteger("opt.cipherLanes.maxKb", 512) << 10;
        private static final int MAX_FLUSHES = 64;

        private ArrayList<CipherQueue> queues = new ArrayList<>(), empty = new ArrayList<>();
        private long bytes;
        private int flushes;
        private boolean scheduled, running;

        private ByteBuf rows = table(256); // belongs to the garbage collector
        private int rowCount, streamCount;
        private long rowBytes;
        private CipherLanes.@Nullable Stream lastStream;
        private final ArrayList<Object> expected = new ArrayList<>(); // with the check: bytes and buffer, in turns

        static Batch current() {
            return CURRENT.get();
        }

        private static ByteBuf table(final int rows) {
            return Unpooled.wrappedBuffer(ByteBuffer.allocateDirect(rows * CipherLanes.ROW_BYTES));
        }

        boolean list(final CipherQueue queue, final SingleThreadEventLoop loop) {
            if (!this.scheduled) {
                try {
                    loop.executeAfterEventLoopIteration(this);
                } catch (final RejectedExecutionException ex) {
                    return false; // the loop has ended
                }
                this.scheduled = true;
            }
            this.queues.add(queue);
            queue.listed = true;
            return true;
        }

        void forget(final CipherQueue queue) {
            if (queue.listed) {
                this.queues.remove(queue);
                queue.listed = false;
            }
        }

        void flushAsked() {
            if (++this.flushes >= MAX_FLUSHES || this.bytes >= MAX_BYTES) {
                this.encryptAll();
            }
        }

        @Override
        public void run() {
            this.scheduled = false;
            this.encryptAll();
        }

        private void encryptAll() {
            if (this.running) {
                return; // from a listener; what it wrote is listed for the end of this turn, or the next one
            }
            this.running = true;
            final ArrayList<CipherQueue> queues = this.queues;
            this.queues = this.empty;
            this.bytes = 0L;
            this.flushes = 0;
            try {
                for (int i = 0, len = queues.size(); i < len; ++i) {
                    final CipherQueue queue = queues.get(i);
                    queue.listed = false;
                    queue.take(this);
                }
                this.encryptRows();
                for (int i = 0, len = queues.size(); i < len; ++i) {
                    try {
                        queues.get(i).passOn();
                    } catch (final Throwable ex) {
                        LOGGER.error("Cannot write to {}", queues.get(i).ctx.channel(), ex); // the others must get theirs
                    }
                }
            } finally {
                queues.clear();
                this.empty = queues;
                this.running = false;
            }
        }

        /** One connection that cannot wait. It stays in the list, with nothing to do. */
        void encrypt(final CipherQueue queue) {
            this.bytes -= queue.bytes;
            queue.take(this);
            this.encryptRows();
        }

        void row(final CipherLanes.Stream cipher, final ByteBuf buffer) {
            final int at = this.rowCount * CipherLanes.ROW_BYTES;
            if (at == this.rows.capacity()) {
                this.rows = table(2 * this.rowCount).setBytes(0, this.rows, 0, at);
            }
            this.rows.setLongLE(at, cipher.address());
            this.rows.setLongLE(at + 8, buffer.memoryAddress() + buffer.readerIndex());
            this.rows.setLongLE(at + 16, buffer.readableBytes());
            final byte[] expected = cipher.expect(buffer);
            if (expected != null) {
                this.expected.add(expected);
                this.expected.add(buffer);
            }
            // nothing fails from here on
            this.rowCount++;
            this.rowBytes += buffer.readableBytes();
            if (this.lastStream != cipher) {
                this.lastStream = cipher;
                this.streamCount++;
            }
        }

        private void encryptRows() {
            if (this.rowCount == 0) {
                return;
            }
            CipherLanes.encrypt(this.rows.memoryAddress(), this.rowCount);
            CipherLanes.CALLS.increment();
            CipherLanes.STREAMS.add(this.streamCount);
            CipherLanes.BYTES.add(this.rowBytes);
            this.rowCount = this.streamCount = 0;
            this.rowBytes = 0L;
            this.lastStream = null;
            if (!this.expected.isEmpty()) {
                try {
                    for (int i = 0; i < this.expected.size(); i += 2) {
                        CipherLanes.Stream.compare((byte[])this.expected.get(i), (ByteBuf)this.expected.get(i + 1));
                    }
                } finally {
                    this.expected.clear();
                }
            }
        }
    }
}
