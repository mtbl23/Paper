package io.papermc.paper.network;

import com.velocitypowered.natives.encryption.VelocityCipher;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.PendingWriteQueue;
import io.netty.channel.SingleThreadEventLoop;
import io.netty.handler.codec.EncoderException;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.PromiseNotifier;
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
 * ({@code Channel#isWritable}). Before the channel is closed or the handler removed, everything that waits is encrypted and passed on. The
 * {@link Guard} next to the socket sees to that when another handler closes or flushes from below the cipher. Nothing waits when another handler
 * could see the bytes after this one or is nearer to the socket than the guard, when the channel is closed, or when there is no event loop that
 * knows turns.
 * <p>
 * A message that cannot be encrypted ends the connection: without it the client could not read what follows.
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
    private final Guard guard = new Guard(this);
    private @Nullable Throwable broken; // why something could not be encrypted; nothing more is written
    private boolean closing; // because of that

    private CipherQueue(final CipherLanes.Stream cipher, final ChannelHandlerContext ctx) {
        this.cipher = cipher;
        this.ctx = ctx;
        this.waiting = new PendingWriteQueue(ctx);
    }

    /** For a handler that was just added. Null when the cipher is another one, or a plugin replaced the channel. */
    public static @Nullable CipherQueue of(final VelocityCipher cipher, final ChannelHandlerContext ctx) {
        if (!(cipher instanceof CipherLanes.Stream stream) || !ctx.channel().getClass().getName().startsWith("io.netty.channel.")) {
            return null;
        }
        final CipherQueue queue = new CipherQueue(stream, ctx);
        ctx.pipeline().addFirst(queue.guard);
        return queue;
    }

    /** The handler was removed. */
    public void removed() {
        this.finish();
        if (this.ctx.pipeline().context(this.guard) != null) {
            this.ctx.pipeline().remove(this.guard);
        }
    }

    /**
     * The first handler of the pipeline. A handler between the cipher and the socket, a decoder for example, may close or flush from its own place.
     * That does not pass the cipher, but it passes here, and what waits goes first.
     */
    public static final class Guard extends ChannelOutboundHandlerAdapter {
        private final CipherQueue queue;

        private Guard(final CipherQueue queue) {
            this.queue = queue;
        }

        @Override
        public void flush(final ChannelHandlerContext ctx) {
            if (!this.queue.waiting.isEmpty() || !this.queue.ready.isEmpty()) {
                this.queue.flush = true;
                this.queue.finish();
            }
            ctx.flush();
        }

        @Override
        public void close(final ChannelHandlerContext ctx, final ChannelPromise promise) {
            this.queue.finish();
            ctx.close(promise);
        }

        @Override
        public void disconnect(final ChannelHandlerContext ctx, final ChannelPromise promise) {
            this.queue.finish();
            ctx.disconnect(promise);
        }

        @Override
        public void deregister(final ChannelHandlerContext ctx, final ChannelPromise promise) {
            this.queue.leave();
            ctx.deregister(promise);
        }

        @Override
        public void handlerRemoved(final ChannelHandlerContext ctx) {
            this.queue.finish();
        }
    }

    public void write(final Object msg, final ChannelPromise promise) {
        if (this.broken != null) {
            io.netty.util.ReferenceCountUtil.release(msg);
            promise.tryFailure(new EncoderException(this.broken));
            return;
        }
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
        if (this.broken != null) {
            io.netty.util.ReferenceCountUtil.release(msg);
            this.ready(this.broken, promise, this.ctx);
        } else {
            this.ready(msg instanceof ByteBuf buffer ? this.encryptNow(buffer) : msg, promise, this.ctx); // others as MessageToMessageEncoder does
        }
        this.passOn();
    }

    private Object encryptNow(ByteBuf buffer) {
        try {
            buffer = this.own(buffer);
            this.cipher.process(buffer);
            return buffer;
        } catch (final Throwable ex) {
            this.broken = ex;
            io.netty.util.ReferenceCountUtil.safeRelease(buffer);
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

    /** Whether the bytes go from here to the socket without passing a handler that is not the server's, and nothing is nearer to it than the guard. */
    private boolean isLast() {
        ChannelHandler first = null;
        if (PREVIOUS == null) {
            for (final Map.Entry<String, ChannelHandler> entry : this.ctx.pipeline()) {
                final ChannelHandler handler = entry.getValue();
                if (first == null) {
                    first = handler;
                }
                if (handler == this.ctx.handler()) {
                    return first == this.guard;
                }
                if (handler != this.guard && !passesOn(handler)) {
                    return false;
                }
            }
            return false;
        }
        Object at = (Object)PREVIOUS.getVolatile((Object)this.ctx);
        for (Object next; (next = (Object)PREVIOUS.getVolatile(at)) != null; at = next) { // the last one is netty's own, for the socket
            first = ((ChannelHandlerContext)at).handler();
            if (first != this.guard && !passesOn(first)) {
                return false;
            }
        }
        return first == this.guard;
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

    /**
     * Moves what waits to {@link #ready} and adds the rows for it, which have to be encrypted before anything else happens. Calls no listeners.
     * What is in there as a buffer has a row. When a message fails, what came before it still goes on, and nothing after it.
     */
    private void take(final Batch batch) {
        this.bytes = 0;
        for (Object msg; (msg = this.waiting.current()) != null;) {
            ByteBuf buffer = null;
            Throwable failure = this.broken;
            if (failure == null) {
                try {
                    buffer = ((ByteBuf)msg).retain();
                } catch (final Throwable ex) { // somebody released it once too often
                    failure = ex;
                }
            }
            final ChannelPromise promise = this.waiting.remove(); // releases it once
            if (!promise.setUncancellable()) {
                if (buffer != null) {
                    buffer.release(); // cancelled before it was encrypted, so the stream goes on without it
                }
                continue;
            }
            if (buffer != null) {
                boolean added = false;
                try {
                    buffer = this.own(buffer);
                    this.ready(buffer, promise, null);
                    added = true;
                    batch.row(this.cipher, buffer);
                    continue;
                } catch (final Throwable ex) {
                    failure = ex;
                    if (added) {
                        this.ready.removeLast();
                    }
                    io.netty.util.ReferenceCountUtil.safeRelease(buffer);
                }
            }
            this.broken = failure;
            this.ready(failure, promise, null);
        }
    }

    /** What is ready is not encrypted, or something before it is missing: none of it may reach the socket. */
    private void discard(final Throwable cause) {
        this.broken = cause;
        for (int i = this.ready.size(); i > 0; --i) {
            final Ready next = this.ready.poll();
            this.ready(cause, next.promise, next.from);
            if (!(next.message instanceof Throwable)) {
                io.netty.util.ReferenceCountUtil.safeRelease(next.message);
            }
        }
    }

    /**
     * The buffer itself if nobody else can read it, else a copy. The server's own handlers make a new direct buffer for each connection, and the
     * frames that players share are arrays which are copied into one, so a copy is made only for what a plugin wrote. Its own memory may also be
     * behind a buffer that wraps a {@link ByteBuffer} or is composed of others.
     */
    private ByteBuf own(final ByteBuf buffer) {
        if (buffer.hasMemoryAddress() && !buffer.isReadOnly() && buffer.refCnt() == 1 && !isView(buffer) && !wraps(buffer)) {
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

    /** An allocator never makes exactly these classes; {@code Unpooled.wrappedBuffer} does. */
    private static boolean wraps(final ByteBuf buffer) {
        final ByteBuf inner = buffer.unwrap() == null ? buffer : buffer.unwrap();
        return inner instanceof io.netty.buffer.CompositeByteBuf || inner.getClass() == io.netty.buffer.UnpooledUnsafeDirectByteBuf.class
            || inner.getClass() == io.netty.buffer.UnpooledDirectByteBuf.class;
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
                (first == null ? this.ctx : first).write(next.message, this.own(next.promise));
            } catch (final Throwable ex) {
                next.promise.tryFailure(new EncoderException(ex));
                this.discard(ex); // the client misses these bytes
            }
        }
        if (this.flush) {
            this.flush = !this.waiting.isEmpty(); // written by a listener just now
            this.ctx.flush();
        }
        if (this.broken != null && !this.closing) {
            this.closing = true;
            LOGGER.warn("Cannot encrypt for {}, closing the connection", this.ctx.channel(), this.broken);
            this.ctx.channel().close();
        }
    }

    /**
     * Whoever made the promise may complete it while the message waits, and netty refuses a write with a promise that is done. The cipher has gone on
     * by then, so the bytes must be sent. Nobody can complete or cancel the one that is used for it.
     */
    private ChannelPromise own(final ChannelPromise promise) {
        if (promise.isVoid()) {
            return promise;
        }
        final ChannelPromise own = this.ctx.newPromise();
        own.setUncancellable();
        own.addListener(new PromiseNotifier<>(false, promise));
        return own;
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
                    try {
                        queue.take(this);
                    } catch (final Throwable ex) { // out of memory; the rows it has are complete
                        queue.broken = ex;
                    }
                }
                final Throwable failure = this.encryptRows();
                for (int i = 0, len = queues.size(); failure != null && i < len; ++i) {
                    if (!queues.get(i).ready.isEmpty()) {
                        queues.get(i).discard(failure);
                    }
                }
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
            try {
                queue.take(this);
            } catch (final Throwable ex) {
                queue.broken = ex;
            }
            final Throwable failure = this.encryptRows();
            if (failure != null) {
                queue.discard(failure);
            }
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

        /** Always leaves an empty table. After a failure nobody knows which rows are encrypted. */
        private @Nullable Throwable encryptRows() {
            if (this.rowCount == 0) {
                return null;
            }
            try {
                CipherLanes.encrypt(this.rows.memoryAddress(), this.rowCount);
                CipherLanes.CALLS.increment();
                CipherLanes.STREAMS.add(this.streamCount);
                CipherLanes.BYTES.add(this.rowBytes);
                for (int i = 0; i < this.expected.size(); i += 2) {
                    CipherLanes.Stream.compare((byte[])this.expected.get(i), (ByteBuf)this.expected.get(i + 1));
                }
                return null;
            } catch (final Throwable ex) {
                return ex;
            } finally {
                this.rowCount = this.streamCount = 0;
                this.rowBytes = 0L;
                this.lastStream = null;
                this.expected.clear();
            }
        }
    }
}
