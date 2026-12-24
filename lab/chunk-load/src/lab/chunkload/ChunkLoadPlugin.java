package lab.chunkload;

import com.mojang.authlib.GameProfile;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.local.LocalAddress;
import io.netty.util.ReferenceCountUtil;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.EventLoopGroupHolder;
import net.minecraft.world.level.GameType;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Lab only: in-process players that only make chunks load and generate through the real player chunk loader, to profile the chunk worker.
 * Explorers walk straight lines and wait for the chunk they enter; teleporters jump to a seeded place every few seconds.
 * -Dchunkload.explore=9 .teleport=5 .nether=2 .end=1 .speed=6 (blocks per second) .jump=25 (seconds) .seconds=120 .seed=1
 */
public final class ChunkLoadPlugin extends JavaPlugin implements Listener {

    private static final int EXPLORE = Integer.getInteger("chunkload.explore", 9);
    private static final int TELEPORT = Integer.getInteger("chunkload.teleport", 5);
    private static final int NETHER = Integer.getInteger("chunkload.nether", 2);
    private static final int END = Integer.getInteger("chunkload.end", 1);
    private static final double SPEED = Double.parseDouble(System.getProperty("chunkload.speed", "6"));
    private static final int JUMP = Integer.getInteger("chunkload.jump", 25);
    private static final int SECONDS = Integer.getInteger("chunkload.seconds", 120);
    private static final long SEED = Long.getLong("chunkload.seed", 1L);

    private static final class Bot {
        ServerPlayer player;
        Connection connection;
        volatile Channel channel;
        Random random;
        double x, z, dirX, dirZ;
        boolean jumps, pending;
        int next;
        long steps, busy;
        final ConcurrentLinkedQueue<Packet<?>> acks = new ConcurrentLinkedQueue<>();
    }

    private final List<Bot> bots = new ArrayList<>();
    private long loaded, generated;
    private int tick;
    private Map<String, Long> cpuStart;
    private long wallStart;

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void onChunk(final ChunkLoadEvent event) {
        if (event.isNewChunk()) {
            ++this.generated;
        } else {
            ++this.loaded;
        }
    }

    @EventHandler
    public void onLoad(final ServerLoadEvent event) throws Exception {
        final String hash = System.getProperty("chunkload.hash");
        if (hash != null) {
            LoadHash.run(java.nio.file.Path.of(hash));
            return;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        for (int i = 0; i < EXPLORE + TELEPORT + NETHER + END; ++i) {
            this.bots.add(this.join(server, i));
        }
        this.loaded = this.generated = 0L;
        this.cpuStart = threads();
        this.wallStart = System.nanoTime();
        Bukkit.getScheduler().runTaskTimer(this, this::step, 1L, 1L);
    }

    private static World world(final World.Environment environment) {
        return Bukkit.getWorlds().stream().filter(w -> w.getEnvironment() == environment).findFirst().orElseThrow();
    }

    private Bot join(final MinecraftServer server, final int i) throws Exception {
        final Bot b = new Bot();
        b.random = new Random(SEED * 1000003L + i * 7919L);
        final double angle = b.random.nextDouble() * Math.PI * 2.0;
        b.dirX = Math.cos(angle);
        b.dirZ = Math.sin(angle);
        final World world;
        double start = 1500.0;
        if (i < EXPLORE) {
            world = world(World.Environment.NORMAL);
        } else if (i < EXPLORE + TELEPORT) {
            world = world(World.Environment.NORMAL);
            b.jumps = true;
        } else if (i < EXPLORE + TELEPORT + NETHER) {
            world = world(World.Environment.NETHER);
            start = 300.0;
        } else {
            world = world(World.Environment.THE_END);
        }
        final double place = i * 2.399963;
        b.x = Math.cos(place) * start;
        b.z = Math.sin(place) * start;
        final ServerLevel level = ((CraftWorld)world).getHandle();

        final LocalAddress address = new LocalAddress("chunkload-" + i);
        final EventLoopGroupHolder local = EventLoopGroupHolder.local();
        b.connection = new Connection(PacketFlow.SERVERBOUND);
        final CountDownLatch accepted = new CountDownLatch(1);
        new ServerBootstrap().channel(local.serverChannelCls()).group(local.eventLoopGroup()).childHandler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(final Channel channel) {
                b.channel = channel;
                Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null);
                b.connection.configurePacketHandler(channel.pipeline());
                channel.pipeline().addLast("lab_tap", new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
                        if (msg instanceof ClientboundKeepAlivePacket k) {
                            b.acks.add(new ServerboundKeepAlivePacket(k.getId()));
                        } else if (msg instanceof ClientboundChunkBatchFinishedPacket) {
                            b.acks.add(new ServerboundChunkBatchReceivedPacket(25.0F));
                        }
                        super.write(ctx, msg, promise);
                    }
                });
                channel.pipeline().addLast("lab_ready", new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelActive(final ChannelHandlerContext ctx) {
                        accepted.countDown();
                    }
                });
            }
        }).bind(address).syncUninterruptibly();
        new Bootstrap().channel(local.channelCls()).group(local.eventLoopGroup()).handler(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
                ReferenceCountUtil.release(msg);
            }
        }).connect(address).syncUninterruptibly();
        if (!accepted.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("bot " + i + " did not connect");
        }
        b.channel.eventLoop().submit(() -> {}).get();
        b.channel.eventLoop().submit(() -> b.connection.setupCompression(server.getCompressionThreshold(), true)).get();
        b.connection.setupOutboundProtocol(GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(server.registryAccess())));
        final CommonListenerCookie cookie = CommonListenerCookie.createInitial(new GameProfile(new UUID(0x4321L, 0x8765L + i), "Load" + i), false);
        final ServerPlayer p = new ServerPlayer(server, level, cookie.gameProfile(), cookie.clientInformation());
        b.player = p;
        p.snapTo(b.x, 200.0, b.z, 0.0F, 0.0F);
        server.getPlayerList().placeNewPlayer(b.connection, p, cookie);
        server.getConnection().getConnections().add(b.connection);
        p.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
        p.setGameMode(GameType.CREATIVE);
        p.getAbilities().flying = true;
        p.onUpdateAbilities();
        return b;
    }

    private void step() {
        ++this.tick;
        for (final Bot b : this.bots) {
            Packet<?> ack;
            while ((ack = b.acks.poll()) != null) {
                if (ack instanceof ServerboundKeepAlivePacket k) {
                    b.player.connection.handleKeepAlive(k);
                } else if (ack instanceof ServerboundChunkBatchReceivedPacket c) {
                    b.player.connection.handleChunkBatchReceived(c);
                }
            }
            if (b.pending) {
                ++b.busy;
                continue;
            }
            if (this.tick < b.next) {
                continue;
            }
            if (b.jumps) {
                b.x = (b.random.nextDouble() - 0.5) * 12000.0;
                b.z = (b.random.nextDouble() - 0.5) * 12000.0;
                b.next = this.tick + JUMP * 20 + b.random.nextInt(100);
            } else {
                b.x += b.dirX * SPEED / 2.0;
                b.z += b.dirZ * SPEED / 2.0;
                b.next = this.tick + 10;
            }
            b.pending = true;
            final World world = b.player.level().getWorld();
            world.getChunkAtAsync((int)Math.floor(b.x) >> 4, (int)Math.floor(b.z) >> 4, true).thenAccept(chunk -> Bukkit.getScheduler().runTask(this, () -> {
                b.pending = false;
                ++b.steps;
                b.player.absSnapTo(b.x, 200.0, b.z, 0.0F, 0.0F);
                b.player.connection.resetPosition();
                b.player.level().getChunkSource().move(b.player);
            }));
        }
        if (this.tick % 200 == 0) {
            this.report();
        }
        if (this.tick >= SECONDS * 20) {
            this.report();
            if (jdk.jfr.FlightRecorder.isInitialized()) {
                jdk.jfr.FlightRecorder.getFlightRecorder().getRecordings().forEach(jdk.jfr.Recording::stop);
            }
            this.tick = Integer.MIN_VALUE;
            System.out.println("[chunkload] OK");
            Bukkit.shutdown();
        }
    }

    private void report() {
        final double wall = (System.nanoTime() - this.wallStart) / 1.0e9;
        final Map<String, Double> cpu = new TreeMap<>();
        threads().forEach((name, ns) -> cpu.merge(name, (ns - this.cpuStart.getOrDefault(name, 0L)) / 1.0e9, Double::sum));
        final StringBuilder line = new StringBuilder(String.format("[chunkload] t=%.0f loaded=%d generated=%d steps=%d busy=%d cpu", wall, this.loaded, this.generated,
            this.bots.stream().mapToLong(b -> b.steps).sum(), this.bots.stream().mapToLong(b -> b.busy).sum()));
        cpu.forEach((name, s) -> {
            if (s > 0.5) {
                line.append(String.format(" [%s %.1f]", name, s));
            }
        });
        System.out.println(line);
    }

    private static Map<String, Long> threads() {
        final var bean = (com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
        final long[] ids = bean.getAllThreadIds();
        final long[] cpu = bean.getThreadCpuTime(ids);
        final var infos = bean.getThreadInfo(ids);
        final Map<String, Long> ret = new TreeMap<>();
        for (int i = 0; i < ids.length; ++i) {
            if (infos[i] != null) {
                ret.merge(infos[i].getThreadName(), cpu[i], Long::sum);
            }
        }
        return ret;
    }
}
