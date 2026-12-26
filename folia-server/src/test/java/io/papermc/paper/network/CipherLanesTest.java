package io.papermc.paper.network;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.timeout.ReadTimeoutHandler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import net.minecraft.network.CipherEncoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real sockets, with all connections on one event loop. -Dcipher.seconds and -Dcipher.seed make the random test longer or repeat it. */
@org.bukkit.support.environment.Normal
@Timeout(value = 20, unit = TimeUnit.MINUTES)
class CipherLanesTest {

    private EventLoopGroup group;
    private PooledByteBufAllocator allocator;
    private Channel server;
    private final LinkedBlockingQueue<Channel> accepted = new LinkedBlockingQueue<>();
    private long stateMemory;

    @BeforeEach
    void start() throws Exception {
        final String describe = CipherLanes.describe();
        assumeTrue(!describe.contains("for this system") && !describe.contains("no AES instructions"), describe);
        assertTrue(CipherLanes.isAvailable(), describe);
        this.stateMemory = UnpooledByteBufAllocator.DEFAULT.metric().usedDirectMemory();
        this.allocator = new PooledByteBufAllocator(true);
        this.group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        this.server = new ServerBootstrap().group(this.group).channel(NioServerSocketChannel.class)
            .childOption(ChannelOption.ALLOCATOR, this.allocator).childOption(ChannelOption.TCP_NODELAY, true)
            .childHandler(new ChannelInitializer<>() {
                @Override
                protected void initChannel(final Channel channel) {
                    channel.pipeline().addLast(new FlushConsolidationHandler()).addLast("timeout", new ReadTimeoutHandler(600))
                        .addLast("prepender", new Varint21LengthFieldPrepender());
                    CipherLanesTest.this.accepted.add(channel);
                }
            }).bind("127.0.0.1", 0).sync().channel();
    }

    @AfterEach
    void stop() throws Exception {
        if (this.group == null) {
            return;
        }
        this.group.shutdownGracefully(0L, 20L, TimeUnit.SECONDS).sync();
        for (final PoolArenaMetric arena : this.allocator.metric().directArenas()) {
            assertEquals(0, arena.numActiveAllocations(), "direct buffers left");
        }
        for (final PoolArenaMetric arena : this.allocator.metric().heapArenas()) {
            assertEquals(0, arena.numActiveAllocations(), "heap buffers left");
        }
        assertEquals(this.stateMemory, UnpooledByteBufAllocator.DEFAULT.metric().usedDirectMemory(), "cipher state left");
    }

    private static byte[] bytes(final Random random, final int length) {
        final byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }

    private static Cipher java(final byte[] key, final byte[] iv) throws Exception {
        final Cipher cipher = Cipher.getInstance("AES/CFB8/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher;
    }

    private static byte[] java(final Cipher cipher, final byte[] text) {
        final byte[] bytes = cipher.update(text);
        return bytes == null ? new byte[0] : bytes;
    }

    // NIST SP 800-38A, F.3.7 CFB8-AES128.Encrypt
    @Test
    void nistVector() throws Exception {
        final HexFormat hex = HexFormat.of();
        final CipherLanes.Stream cipher = new CipherLanes.Stream(hex.parseHex("2b7e151628aed2a6abf7158809cf4f3c"), hex.parseHex("000102030405060708090a0b0c0d0e0f"));
        final ByteBuf text = this.allocator.directBuffer().writeBytes(hex.parseHex("6bc1bee22e409f96e93d7e117393172aae2d"));
        cipher.process(text);
        assertEquals("3b79424c9c0dd436bace9e0ed4586a4f32b9", io.netty.buffer.ByteBufUtil.hexDump(text));
        text.release();
        cipher.close();
        cipher.close();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, cipher::address);
    }

    @Test
    void anyLanesAndLengths() throws Exception {
        final Random random = new Random(Long.getLong("cipher.seed", 7L));
        for (int round = 0, rounds = Integer.getInteger("cipher.rounds", 400); round < rounds; ++round) {
            // more than 512 now and then: the native code does them in parts
            final int streams = round % 40 == 0 ? 500 + random.nextInt(200) : 1 + random.nextInt(20);
            final CipherLanes.Stream[] ciphers = new CipherLanes.Stream[streams];
            final Cipher[] expected = new Cipher[streams];
            for (int i = 0; i < streams; ++i) {
                final byte[] key = bytes(random, 16), iv = bytes(random, 16);
                ciphers[i] = new CipherLanes.Stream(key, iv);
                expected[i] = java(key, iv);
            }
            for (int call = 0; call < 3; ++call) { // the state goes from call to call
                final ByteBuf rows = this.allocator.directBuffer();
                final List<ByteBuf> buffers = new ArrayList<>();
                final List<byte[]> want = new ArrayList<>();
                for (int i = 0; i < streams; ++i) {
                    for (int part = random.nextInt(5); part > 0; --part) {
                        final int length = switch (random.nextInt(8)) {
                            case 0 -> 0;
                            case 1 -> random.nextInt(5000);
                            case 2 -> 16 * random.nextInt(9);
                            default -> random.nextInt(50);
                        };
                        final byte[] text = bytes(random, length);
                        final ByteBuf buffer = this.allocator.directBuffer(length + 40).writeZero(1 + random.nextInt(19));
                        final int from = buffer.writerIndex();
                        buffer.writeBytes(text).writeZero(20);
                        rows.writeLongLE(ciphers[i].address()).writeLongLE(buffer.memoryAddress() + from).writeLongLE(length);
                        final byte[] all = new byte[buffer.readableBytes()]; // nothing before or behind the text may change
                        System.arraycopy(java(expected[i], text), 0, all, from, length);
                        buffers.add(buffer);
                        want.add(all);
                    }
                }
                CipherLanes.encrypt(rows.memoryAddress(), rows.readableBytes() / CipherLanes.ROW_BYTES);
                for (int i = 0; i < buffers.size(); ++i) {
                    final byte[] actual = new byte[want.get(i).length];
                    buffers.get(i).readBytes(actual).release();
                    assertArrayEquals(want.get(i), actual);
                }
                rows.release();
            }
            for (final CipherLanes.Stream cipher : ciphers) {
                cipher.close();
            }
        }
    }

    /** A handler of a plugin between the encryption and the socket. */
    private static final class Xor extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) {
            final ByteBuf buffer = (ByteBuf)msg;
            for (int i = buffer.readerIndex(); i < buffer.writerIndex(); ++i) {
                buffer.setByte(i, buffer.getByte(i) ^ 0x5a);
            }
            ctx.write(buffer, promise);
        }
    }

    private record Part(byte[] bytes, boolean encrypted, boolean xor, ChannelPromise cancelled) {
    }

    /** One connection, the bytes that its client has to get, and what the client got. Everything but the client on the event loop. */
    private final class Player {
        final Channel channel;
        final byte[] key;
        final List<Part> parts = new ArrayList<>();
        final List<ChannelPromise> promises = new ArrayList<>();
        final CompletableFuture<byte[]> received = new CompletableFuture<>();
        final Socket socket;
        boolean encrypted, xor, closed, broken, removed;

        Player(final Random random) throws Exception {
            this.key = CipherLanesTest.bytes(random, 16);
            final InetSocketAddress address = (InetSocketAddress)CipherLanesTest.this.server.localAddress();
            this.socket = new Socket(address.getAddress(), address.getPort());
            this.channel = CipherLanesTest.this.accepted.take();
            Thread.ofVirtual().start(() -> {
                final ByteArrayOutputStream all = new ByteArrayOutputStream();
                try {
                    this.socket.getInputStream().transferTo(all);
                } catch (final IOException ex) {
                    // reset
                }
                this.received.complete(all.toByteArray());
            });
        }

        void encrypt() throws Exception { // as Connection#setEncryptionKey
            this.channel.pipeline().addBefore("prepender", "encrypt", new CipherEncoder(CipherLanes.forEncryption(new SecretKeySpec(this.key, "AES"))));
            this.encrypted = true;
        }

        /** Through the handler that adds the length, as a packet. */
        ChannelPromise packet(final ByteBuf buffer) {
            final int length = buffer.readableBytes();
            final byte[] header = length < 128 ? new byte[] {(byte)length} : length < 16384 ? new byte[] {(byte)(length | 128), (byte)(length >> 7)}
                : new byte[] {(byte)(length | 128), (byte)(length >> 7 | 128), (byte)(length >> 14)};
            final byte[] all = Arrays.copyOf(header, header.length + length);
            buffer.getBytes(buffer.readerIndex(), all, header.length, length);
            final ChannelPromise promise = this.expect(all);
            this.channel.write(buffer, promise);
            return promise;
        }

        /** Past it, as the frames of shared packets. */
        ChannelPromise frame(final ByteBuf buffer) {
            final byte[] all = new byte[buffer.readableBytes()];
            buffer.getBytes(buffer.readerIndex(), all);
            final ChannelPromise promise = this.expect(all);
            final ChannelHandlerContext ctx = this.channel.pipeline().context("prepender");
            if (ctx == null) { // after the end
                buffer.release();
                promise.setFailure(new java.nio.channels.ClosedChannelException());
            } else {
                ctx.write(buffer, promise);
            }
            return promise;
        }

        private ChannelPromise expect(final byte[] bytes) {
            final ChannelPromise promise = this.channel.newPromise();
            this.promises.add(promise);
            if (this.channel.isActive()) {
                this.parts.add(new Part(bytes, this.encrypted, this.xor, promise));
            }
            return promise;
        }

        /** The client got the right bytes, and if all writes succeeded, or have to, all of them. */
        void check(final boolean haveToSucceed) throws Exception {
            final byte[] actual = this.received.get(60L, TimeUnit.SECONDS);
            this.channel.closeFuture().sync();
            for (int i = 0; i < 2 && !CipherLanesTest.this.group.isTerminated(); ++i) {
                CipherLanesTest.this.onLoop(() -> null); // the rest of the turn in which it was closed
            }
            final boolean everything = haveToSucceed || !this.broken && this.promises.stream().allMatch(promise -> promise.isSuccess() || promise.isCancelled());
            final ByteArrayOutputStream expected = new ByteArrayOutputStream();
            final Cipher cipher = java(this.key, this.key);
            String where = "";
            for (final Part part : this.parts) {
                if (where.length() < 400 && Arrays.mismatch(actual, 0, Math.min(actual.length, expected.size()), expected.toByteArray(), 0, Math.min(actual.length, expected.size())) >= 0) {
                    where += " | " + (part.encrypted ? "encrypted " : "") + (part.xor ? "xor " : "") + part.cancelled + " " + part.bytes.length + " from " + expected.size();
                }
                if (part.cancelled.isCancelled()) {
                    continue;
                }
                final byte[] bytes = part.encrypted ? java(cipher, part.bytes) : part.bytes.clone();
                for (int i = 0; part.xor && i < bytes.length; ++i) {
                    bytes[i] ^= 0x5a;
                }
                expected.write(bytes);
            }
            final byte[] all = expected.toByteArray();
            assertArrayEquals(everything ? all : Arrays.copyOf(all, actual.length), actual, where);
            for (final ChannelPromise promise : this.promises) {
                assertTrue(promise.isDone());
                assertTrue(!everything || promise.isSuccess() || promise.isCancelled());
            }
        }
    }

    private <T> T onLoop(final Callable<T> action) throws Exception {
        return this.server.eventLoop().submit(action).get(60L, TimeUnit.SECONDS);
    }

    private ByteBuf direct(final byte[] bytes) {
        return this.allocator.directBuffer(Math.max(1, bytes.length)).writeBytes(bytes);
    }

    @Test
    void oneCallForAllConnectionsOfATurn() throws Exception {
        final Random random = new Random(3L);
        final Player[] players = new Player[20];
        for (int i = 0; i < players.length; ++i) {
            players[i] = new Player(random);
        }
        final long calls = this.onLoop(() -> {
            for (final Player player : players) {
                player.packet(this.direct(bytes(random, 50))); // still without encryption
                player.encrypt();
            }
            final long before = CipherLanes.CALLS.sum();
            for (final Player player : players) {
                player.packet(this.direct(bytes(random, 200)));
                player.packet(this.direct(bytes(random, 20000)));
                assertFalse(player.promises.get(1).isDone());
                player.channel.flush();
            }
            assertEquals(before, CipherLanes.CALLS.sum());
            return before;
        });
        // the end of that turn comes before a task that was sent later
        this.onLoop(() -> {
            assertEquals(calls + 1, CipherLanes.CALLS.sum());
            for (final Player player : players) {
                assertTrue(player.promises.get(1).isDone());
                player.channel.close();
            }
            return null;
        });
        for (final Player player : players) {
            player.check(true);
        }
    }

    @Test
    void waitingBytesCountAsUnsent() throws Exception {
        final Player player = new Player(new Random(4L));
        this.onLoop(() -> {
            player.encrypt();
            player.channel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
            player.packet(this.direct(new byte[3000]));
            assertFalse(player.channel.isWritable());
            player.channel.flush();
            assertFalse(player.channel.isWritable());
            return null;
        });
        this.onLoop(() -> {
            assertTrue(player.channel.isWritable());
            return player.channel.close();
        });
        player.check(true);
    }

    @Test
    void listenersWriteAndWritesAreCancelled() throws Exception {
        final Player player = new Player(new Random(8L));
        this.onLoop(() -> {
            player.encrypt();
            player.packet(this.direct(new byte[100])).addListener(first -> {
                player.packet(this.direct(new byte[90])).addListener(second -> player.packet(this.direct(new byte[80])));
                player.packet(this.direct(new byte[70])).cancel(false);
                player.channel.flush();
            });
            player.packet(this.direct(new byte[60])).cancel(false);
            player.channel.flush();
            return null;
        });
        this.onLoop(() -> null);
        this.onLoop(() -> {
            assertEquals(5, player.promises.size());
            assertEquals(2L, player.promises.stream().filter(ChannelPromise::isSuccess).count()); // sent without another flush
            assertFalse(player.promises.get(4).isDone());
            player.channel.flush();
            return player.channel.close();
        });
        player.check(true);
    }

    @Test
    void nothingFollowsAMessageThatEndsTheConnection() throws Exception {
        final Player player = new Player(new Random(12L));
        this.onLoop(() -> {
            player.encrypt();
            player.packet(this.direct(new byte[50]));
            player.packet(this.direct(new byte[40])).addListener(ChannelFutureListener.CLOSE);
            player.channel.flush();
            assertTrue(player.channel.isOpen());
            net.minecraft.network.CipherEncoder.finish(player.channel); // as Connection does when a listener is given
            assertFalse(player.channel.isOpen());
            player.packet(this.direct(new byte[30])); // in the same turn
            player.channel.flush();
            assertEquals(2, player.parts.size());
            return null;
        });
        player.check(false);
        assertEquals(2L, player.promises.stream().filter(ChannelPromise::isSuccess).count());
        assertEquals(player.parts.stream().mapToInt(part -> part.bytes.length).sum(), player.received.get().length);
    }

    /** Another connection waits before and after the one that fails. */
    @Test
    void whatCannotBeEncryptedEndsOnlyItsConnection() throws Exception {
        for (int way = 0; way < 3; ++way) {
            final int kind = way;
            final Player[] players = {new Player(new Random(1L)), new Player(new Random(2L)), new Player(new Random(3L))};
            final Player bad = players[1];
            final CipherLanes.Stream cipher = new CipherLanes.Stream(bad.key, bad.key);
            this.onLoop(() -> {
                players[0].encrypt();
                bad.channel.pipeline().addBefore("prepender", "encrypt", new CipherEncoder(cipher));
                bad.encrypted = true;
                players[2].encrypt();
                for (final Player player : players) {
                    player.frame(this.direct(new byte[100]));
                    if (player == bad) {
                        final ByteBuf buffer = this.direct(new byte[70]);
                        player.frame(buffer);
                        if (kind == 0) {
                            buffer.release(); // once too often
                        } else {
                            cipher.close(); // no row can be made for any of them
                        }
                        if (kind == 2) {
                            player.channel.pipeline().addBefore("prepender", "plugin", new Xor()); // the next one does not wait
                            player.channel.pipeline().addFirst("below", new Xor());
                        }
                        player.frame(this.direct(new byte[60]));
                    }
                    player.channel.flush();
                }
                return null;
            });
            this.onLoop(() -> null);
            final byte[] received = bad.received.get(60L, TimeUnit.SECONDS);
            assertArrayEquals(kind == 0 ? java(java(bad.key, bad.key), new byte[100]) : new byte[0], received); // nothing without encryption
            assertFalse(bad.channel.isOpen());
            assertTrue(bad.promises.stream().allMatch(ChannelPromise::isDone));
            assertEquals(kind == 0 ? 1L : 0L, bad.promises.stream().filter(ChannelPromise::isSuccess).count());
            for (final Player player : new Player[] {players[0], players[2]}) {
                this.onLoop(() -> {
                    assertTrue(player.promises.get(0).isSuccess());
                    player.frame(this.direct(new byte[30])); // still in use
                    player.channel.flush();
                    return null;
                });
                this.onLoop(() -> {
                    assertTrue(player.promises.get(1).isSuccess());
                    return player.channel.close();
                });
                player.check(true);
            }
        }
    }

    /** Decoders are nearer to the socket than the cipher, so what they close or flush does not pass it. */
    @Test
    void anotherHandlerClosesOrFlushesFromBelow() throws Exception {
        for (int way = 0; way < 6; ++way) {
            final int kind = way;
            final Player player = new Player(new Random(way));
            this.onLoop(() -> {
                player.encrypt();
                final io.netty.channel.ChannelInboundHandlerAdapter plugin = new io.netty.channel.ChannelInboundHandlerAdapter();
                if (kind < 3) {
                    player.channel.pipeline().addBefore("encrypt", "plugin", plugin);
                } else {
                    player.channel.pipeline().addFirst("plugin", plugin);
                }
                final ChannelHandlerContext ctx = player.channel.pipeline().context("plugin");
                final ChannelPromise first = player.packet(this.direct(new byte[90])), last = player.packet(this.direct(new byte[80]));
                if (kind % 3 == 0) {
                    ctx.flush();
                    assertTrue(first.isSuccess() && last.isSuccess());
                    player.channel.close();
                } else {
                    player.channel.flush();
                    if (kind % 3 == 1) {
                        ctx.close();
                    } else {
                        ctx.disconnect();
                    }
                    assertTrue(first.isSuccess() && last.isSuccess());
                }
                return null;
            });
            player.check(true);
        }
    }

    @Test
    void theOwnerCompletesThePromiseOfAWaitingMessage() throws Exception {
        final Player player = new Player(new Random(21L));
        this.onLoop(() -> {
            player.encrypt();
            player.packet(this.direct(new byte[90]));
            assertTrue(player.packet(this.direct(new byte[80])).trySuccess());
            player.packet(this.direct(new byte[70]));
            player.channel.flush();
            return null;
        });
        this.onLoop(() -> player.channel.close());
        player.check(true);
    }

    @Test
    void lastMessageBeforeTheEnd() throws Exception {
        for (int way = 0; way < 7; ++way) {
            final int kind = way;
            final Player player = new Player(new Random(way)), other = new Player(new Random(100 + way));
            this.onLoop(() -> {
                player.encrypt();
                other.encrypt();
                other.packet(this.direct(new byte[333])); // waits meanwhile
                other.channel.flush();
                player.packet(this.direct(new byte[100]));
                final ChannelPromise last = player.packet(this.direct(new byte[200]));
                switch (kind) {
                    case 0 -> { // the usual disconnect
                        last.addListener(ChannelFutureListener.CLOSE);
                        player.channel.flush();
                    }
                    case 1 -> {
                        player.channel.flush();
                        player.channel.close();
                        assertTrue(last.isSuccess());
                    }
                    case 2 -> {
                        player.channel.flush();
                        player.channel.disconnect();
                    }
                    case 3 -> { // the handler goes, the rest is not encrypted
                        player.channel.pipeline().remove("encrypt");
                        player.encrypted = false;
                        player.packet(this.direct(new byte[50]));
                        player.channel.flush();
                        player.channel.close();
                    }
                    case 4 -> { // another one takes its place: only what comes later passes it
                        player.channel.flush();
                        player.channel.pipeline().replace("encrypt", "encrypt", new Xor());
                        assertTrue(last.isSuccess());
                        player.encrypted = false;
                        player.xor = true;
                        player.packet(this.direct(new byte[50]));
                        player.channel.flush();
                        player.channel.close();
                    }
                    case 6 -> { // a listener writes while the handler goes: behind what waits, not encrypted
                        last.addListener(future -> player.packet(this.direct(new byte[70])));
                        player.channel.flush();
                        player.encrypted = false;
                        player.channel.pipeline().remove("encrypt");
                        assertEquals(3, player.parts.size());
                        player.channel.flush();
                        player.channel.close();
                    }
                    case 5 -> { // written but never flushed: fails, as without waiting
                        player.channel.close();
                        assertTrue(last.isDone() && !last.isSuccess());
                    }
                }
                return null;
            });
            player.check(kind != 5);
            if (kind == 5) {
                assertEquals(0, player.received.get().length);
            }
            this.onLoop(() -> other.channel.close());
            other.check(true);
        }
    }

    @Test
    void whatOthersReadIsNotChanged() throws Exception {
        final Random random = new Random(5L);
        final Player[] players = new Player[9];
        for (int i = 0; i < players.length; ++i) {
            players[i] = new Player(random);
        }
        final byte[] text = bytes(random, 700);
        final ByteBuf shared = this.direct(text);
        final ByteBuf heap = Unpooled.copiedBuffer(text), readOnly = this.direct(text);
        final java.nio.ByteBuffer memory = java.nio.ByteBuffer.allocateDirect(text.length).put(text).flip();
        this.onLoop(() -> {
            for (final boolean below : new boolean[] {false, true}) { // also when it does not wait
                for (final Player player : players) {
                    if (below) {
                        player.channel.pipeline().addBefore("encrypt", "plugin", new Xor());
                        player.xor = true;
                    } else {
                        player.encrypt();
                    }
                    player.frame(shared.retain());
                    player.frame(shared.retainedDuplicate());
                    player.frame(shared.retainedSlice(100, 300));
                    player.frame(shared.duplicate().retain());
                    player.frame(heap.retainedDuplicate());
                    player.frame(readOnly.asReadOnly().retain());
                    player.frame(Unpooled.wrappedBuffer(memory.duplicate()));
                    player.frame(this.allocator.compositeDirectBuffer().addComponent(true, shared.retain()));
                    player.channel.flush();
                }
            }
            return null;
        });
        this.onLoop(() -> {
            assertEquals(java.nio.ByteBuffer.wrap(text), memory);
            for (final ByteBuf buffer : new ByteBuf[] {shared, heap, readOnly}) {
                assertEquals(1, buffer.refCnt());
                assertEquals(Unpooled.wrappedBuffer(text), buffer);
                buffer.release();
            }
            for (final Player player : players) {
                player.channel.close();
            }
            return null;
        });
        for (final Player player : players) {
            player.check(true);
        }
    }

    @Test
    void endOfTheEventLoop() throws Exception {
        final Player[] players = new Player[10];
        for (int i = 0; i < players.length; ++i) {
            players[i] = new Player(new Random(i));
        }
        this.onLoop(() -> {
            for (final Player player : players) {
                player.encrypt();
                player.packet(this.direct(new byte[1000]));
            }
            this.group.shutdownGracefully(100L, 20_000L, TimeUnit.MILLISECONDS); // without a quiet period netty leaves the channels open
            for (final Player player : players) {
                player.packet(this.direct(new byte[1000]));
                player.channel.flush();
            }
            return null;
        });
        assertTrue(this.group.awaitTermination(20L, TimeUnit.SECONDS));
        for (final Player player : players) {
            player.check(false);
        }
    }

    @Test
    void otherCiphersGoOneByOne() throws Exception {
        assertNull(CipherLanes.forEncryption(new SecretKeySpec(new byte[32], "AES")));
        final Player player = new Player(new Random(6L));
        this.onLoop(() -> {
            final var velocity = com.velocitypowered.natives.util.Natives.cipher.get().forEncryption(new SecretKeySpec(player.key, "AES"));
            player.channel.pipeline().addBefore("prepender", "encrypt", new CipherEncoder(velocity));
            player.encrypted = true;
            player.packet(this.direct(new byte[1000]));
            player.packet(this.direct(new byte[100]));
            player.channel.flush();
            assertTrue(player.promises.get(1).isSuccess());
            return player.channel.close();
        });
        player.check(true);
    }

    @Test
    void random() throws Exception {
        final long seed = Long.getLong("cipher.seed", 1L);
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("cipher.seconds", 5));
        final Random random = new Random(seed);
        final List<Player> players = new ArrayList<>();
        final int[] counts = new int[2];
        final byte[] sharedText = bytes(random, 900);
        final ByteBuf shared = this.direct(sharedText);
        do {
            while (players.size() < 40) {
                players.add(new Player(random));
            }
            this.onLoop(() -> {
                for (int i = random.nextInt(120); i > 0; --i) {
                    this.act(random, players.get(random.nextInt(players.size())), shared, 0);
                }
                return null;
            });
            for (int i = players.size() - 1; i >= 0; --i) {
                final Player player = players.get(i);
                if (player.closed || player.broken) {
                    this.onLoop(() -> player.channel.close());
                    player.check(false);
                    counts[player.broken ? 1 : 0]++;
                    players.remove(i);
                }
            }
        } while (System.nanoTime() < end);
        for (final Player player : players) {
            this.onLoop(() -> {
                player.channel.flush();
                return player.channel.close();
            });
            player.check(false);
        }
        assertEquals(1, shared.refCnt());
        assertEquals(Unpooled.wrappedBuffer(sharedText), shared);
        shared.release();
        System.out.println("random test: " + counts[0] + " connections closed, " + counts[1] + " cut off; " + CipherLanes.statistics());
    }

    private void act(final Random random, final Player player, final ByteBuf shared, final int depth) throws Exception {
        if (player.closed) {
            final ChannelPromise late = player.packet(this.direct(new byte[10]));
            assertTrue(player.channel.isOpen() || late.isDone() && !late.isSuccess());
            return;
        }
        switch (random.nextInt(100)) {
            case 0 -> { // the last message, then the end
                player.closed = true;
                player.packet(this.direct(bytes(random, random.nextInt(300)))).addListener(ChannelFutureListener.CLOSE);
                player.channel.flush();
            }
            case 1 -> {
                player.closed = true;
                player.channel.flush();
                if (random.nextBoolean() || player.channel.pipeline().context("timeout") == null) {
                    player.channel.close();
                } else {
                    player.channel.pipeline().context("timeout").close(); // from below the cipher
                }
            }
            case 2 -> { // the client is gone
                if (!player.broken) {
                    player.broken = true;
                    player.socket.setSoLinger(true, 0);
                    player.socket.close();
                }
            }
            case 3 -> {
                if (player.encrypted && random.nextInt(4) == 0) {
                    player.encrypted = false; // before: listeners run in there, and what they write comes after what waits
                    player.removed = true; // a second cipher would start a new stream
                    player.channel.pipeline().remove("encrypt");
                    player.closed = true;
                    player.packet(this.direct(bytes(random, 77)));
                    player.channel.flush();
                    player.channel.close();
                }
            }
            case 4, 5, 6, 7 -> {
                if (!player.encrypted && !player.removed && player.channel.isActive()) {
                    player.encrypt();
                }
            }
            case 8, 9, 10 -> {
                if (player.encrypted && player.channel.isActive()) {
                    if (player.xor) {
                        player.channel.pipeline().remove("plugin");
                    } else if (random.nextBoolean()) {
                        player.channel.pipeline().addBefore("encrypt", "plugin", new Xor());
                    } else {
                        player.channel.pipeline().addFirst("plugin", new Xor());
                    }
                    player.xor = !player.xor;
                }
            }
            case 11, 12, 13 -> { // the listener writes, too
                final ChannelPromise promise = player.packet(this.direct(bytes(random, random.nextInt(2000))));
                if (depth < 3) {
                    promise.addListener(future -> this.act(random, player, shared, depth + 1));
                }
                player.channel.flush();
            }
            case 14, 15 -> {
                if (player.encrypted && !player.xor) {
                    player.packet(this.direct(bytes(random, 60))).cancel(false);
                }
            }
            case 16, 17, 18 -> player.frame(shared.retainedSlice(random.nextInt(400), random.nextInt(500)));
            case 19, 20 -> player.frame(shared.retain());
            case 21, 22 -> player.packet(Unpooled.wrappedBuffer(bytes(random, random.nextInt(100))));
            case 23 -> player.frame(this.direct(new byte[0]));
            case 24 -> player.frame(Unpooled.wrappedBuffer(bytes(random, 40)));
            case 25 -> {
                final byte[] bytes = bytes(random, 60);
                player.expect(bytes).trySuccess(); // a promise that tells nothing
                if (player.channel.pipeline().context("prepender") != null) {
                    player.channel.pipeline().context("prepender").write(this.direct(bytes), player.channel.voidPromise());
                }
            }
            case 26 -> player.frame(this.direct(bytes(random, 20000 + random.nextInt(110000))));
            case 27 -> {
                if (player.channel.pipeline().context("timeout") != null) {
                    player.channel.pipeline().context("timeout").flush();
                }
            }
            default -> {
                if (random.nextInt(3) == 0) {
                    player.channel.flush();
                } else if (random.nextBoolean()) {
                    player.packet(this.direct(bytes(random, random.nextInt(random.nextInt(10) == 0 ? 9000 : 120))));
                } else {
                    player.frame(this.direct(bytes(random, 1 + random.nextInt(5000))));
                }
            }
        }
    }
}
