package lab.load;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.destroystokyo.paper.event.server.ServerTickStartEvent;
import com.mojang.authlib.GameProfile;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.local.LocalAddress;
import io.netty.util.ReferenceCountUtil;
import java.io.BufferedWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.EventLoopGroupHolder;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.SpawnerSpawnEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * LAB ONLY. The scripted players of LabReplay, in real time, as a plugin that runs on unmodified Paper-family and Folia-family servers.
 * The script is 20 steps per second of wall time whatever the server manages, as with real clients: a server that ticks late gets
 * several steps in one tick. A player's steps run on its entity scheduler, which is the thread of the region that owns it (on Paper:
 * the server thread), and only touch chunks around that player.
 *
 * Properties: load.out (required), load.players, load.seed, load.warm (s), load.secs, load.join.ms, load.speed, load.teleport.every
 * (steps), load.slots (roles to use, see role()), load.label, load.farm (true: also build and check a small spawner and hopper farm).
 */
public final class RegionLoad extends JavaPlugin implements Listener {
    static final boolean FOLIA = folia();
    private static final int PLAYERS = Integer.getInteger("load.players", 20);
    private static final long SEED = Long.getLong("load.seed", 1L);
    private static final int WARM = Integer.getInteger("load.warm", 120);
    private static final int SECS = Integer.getInteger("load.secs", 180);
    private static final int JOIN_MS = Integer.getInteger("load.join.ms", 250);
    private static final int TELEPORT_EVERY = Integer.getInteger("load.teleport.every", 600);
    private static final double SPEED = Double.parseDouble(System.getProperty("load.speed", "0.28")); // sprinting, blocks per step
    private static final int MAX_STEPS = 40; // a client that is this far behind has lost the connection in all but name
    private static final double MAX_RISE = 8.0; // blocks per step
    private static final long STEP_NS = 50_000_000L;

    // {dimension, x, z}: the same machine areas as LabReplay
    private static final int[][] FARMS = {
        {0, 64, -1472}, {0, 704, 2240}, {0, -704, 64}, {0, 576, 2240}, {1, 64, 1088}, {0, 960, 2496}, {0, 320, 576}, {1, -1088, -192}, {2, 64, -64}
    };

    private enum Role { FARM, EXPLORE, TELEPORT, NETHER, END, CHECK }

    private static final class Bot {
        int index, dim;
        Role role;
        double cx, cz, angle, dirX, dirZ;
        double fixedY = Double.NaN;
        Random rng;
        boolean clip;
        Connection connection;
        volatile Channel channel;
        volatile ServerPlayer player;
        volatile boolean moving; // a teleport has been asked for and has not finished
        final AtomicInteger unconfirmed = new AtomicInteger(); // position packets not answered yet
        final ConcurrentLinkedQueue<Packet<?>> acks = new ConcurrentLinkedQueue<>();
        long nextTeleport;
        long step; // script position; only the owning region touches it
        // written by the owning region, read by the monitor
        volatile long ticks, steps, held, skipped, teleports;
        final AtomicInteger positions = new AtomicInteger(); // position packets sent by the server: 1 for the join, 1 per teleport, the rest are corrections
        volatile double x, z;
        volatile String lost;
        final AtomicLong bytes = new AtomicLong(), packets = new AtomicLong();
    }

    private final List<Bot> bots = new ArrayList<>();
    private final ConcurrentHashMap<ServerPlayer, Bot> byPlayer = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> rows = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, long[]> creatures = new ConcurrentHashMap<>(); // region id -> {next count at tick, creatures}
    private final ConcurrentHashMap<String, AtomicInteger> spawners = new ConcurrentHashMap<>();
    private final AtomicLong errors = new AtomicLong();
    private final com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final ThreadLocal<long[]> cpuStart = ThreadLocal.withInitial(() -> new long[1]);
    private MinecraftServer server;
    private ServerLevel[] levels;
    private Path out;
    private volatile long scriptStart; // nanoTime of step 0; 0 while players are still joining
    private volatile long measureStart, measureEnd; // nanoTime
    private FarmCheck farm;

    private static boolean folia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (final ClassNotFoundException e) {
            return false;
        }
    }

    @Override
    public void onEnable() {
        if (System.getProperty("load.out") == null) {
            this.getLogger().info("load.out is not set, doing nothing");
            return;
        }
        this.out = Path.of(System.getProperty("load.out"));
        this.server = MinecraftServer.getServer();
        this.getServer().getPluginManager().registerEvents(this, this);
        final Thread monitor = new Thread(this::monitor, "load-monitor");
        monitor.setDaemon(true);
        monitor.start();
    }

    // ---------------------------------------------------------------- tick log

    @EventHandler
    public void onTickStart(final ServerTickStartEvent event) {
        this.cpuStart.get()[0] = this.threads.getCurrentThreadCpuTime();
    }

    /** Folia-family: once per region tick, on the thread that ticks the region. Paper-family: once per server tick; the server is region 0. */
    @EventHandler
    public void onTickEnd(final ServerTickEndEvent event) {
        final long end = System.nanoTime();
        final long base = this.measureStart;
        if (base == 0L || this.measureEnd != 0L && end > this.measureEnd) {
            return;
        }
        final double cpu = (this.threads.getCurrentThreadCpuTime() - this.cpuStart.get()[0]) / 1e6;
        final long region;
        final String world;
        final int players, entities, chunks;
        final StringBuilder who = new StringBuilder();
        if (FOLIA) {
            final FoliaSide.Region r = FoliaSide.current();
            region = r.id();
            world = r.world().dimension().identifier().getPath();
            players = r.players().size();
            entities = r.entities();
            chunks = r.chunks();
            for (final ServerPlayer p : r.players()) {
                this.who(who, p);
            }
        } else {
            region = 0L;
            world = "all";
            int e = 0, c = 0;
            for (final ServerLevel level : this.levels) {
                e += level.moonrise$getEntityLookup().getEntityCount();
                c += level.moonrise$getLoadedChunks().size();
            }
            entities = e;
            chunks = c;
            players = this.server.getPlayerList().getPlayers().size();
            for (final ServerPlayer p : this.server.getPlayerList().getPlayers()) {
                this.who(who, p);
            }
        }
        final long[] seen = this.creatures.computeIfAbsent(region, k -> new long[2]); // counted once a second, by the thread that owns them
        if (seen[0]-- <= 0L) {
            seen[0] = 19L;
            seen[1] = this.countCreatures();
        }
        this.rows.add(String.format(Locale.ROOT, "%.3f,%.3f,%.3f,%d,%s,%d,%d,%d,%d,%s,%s", (end - base) / 1e6 - event.getTickDuration(), event.getTickDuration(), cpu,
            region, world, players, entities, seen[1], chunks, Thread.currentThread().getName().replace(',', '_'), who));
    }

    private void who(final StringBuilder to, final ServerPlayer p) {
        final Bot b = this.byPlayer.get(p);
        if (b != null) {
            to.append(to.isEmpty() ? "" : ";").append(b.index);
        }
    }

    private long countCreatures() {
        long n = 0;
        if (FOLIA) {
            for (final Entity e : FoliaSide.entities()) {
                n += e instanceof Mob ? 1 : 0;
            }
        } else {
            for (final ServerLevel level : this.levels) {
                for (final Entity e : level.moonrise$getEntityLookup().getAll()) {
                    n += e instanceof Mob ? 1 : 0;
                }
            }
        }
        return n;
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpawnerSpawn(final SpawnerSpawnEvent event) {
        if (event.getSpawner() != null) {
            final Location at = event.getSpawner().getLocation();
            this.spawners.computeIfAbsent(at.getWorld().getName() + " " + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ(), k -> new AtomicInteger()).incrementAndGet();
        }
    }

    // ---------------------------------------------------------------- monitor thread

    private void monitor() {
        try {
            this.run();
        } catch (final Throwable t) {
            this.getLogger().log(java.util.logging.Level.SEVERE, "load driver failed", t);
            System.out.println("LOAD FAILED " + t);
        }
        this.server.halt(false);
    }

    private void run() throws Exception {
        Files.createDirectories(this.out);
        final CountDownLatch up = new CountDownLatch(1);
        Bukkit.getGlobalRegionScheduler().run(this, t -> { // first tick
            this.levels = new ServerLevel[] {this.server.overworld(), this.server.getLevel(Level.NETHER), this.server.getLevel(Level.END)};
            final World world = this.levels[0].getWorld();
            world.setGameRule(org.bukkit.GameRules.ADVANCE_TIME, false);
            world.setGameRule(org.bukkit.GameRules.ADVANCE_WEATHER, false);
            world.setFullTime(18000L); // midnight: monsters spawn on the surface
            world.setStorm(false);
            up.countDown();
        });
        if (!up.await(300, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the server did not tick");
        }
        if (Boolean.getBoolean("load.farm")) {
            this.farm = new FarmCheck(this, this.levels[0].getWorld());
            this.farm.build();
        }
        for (int i = 0; i < PLAYERS; i++) {
            final Bot b = this.role(i);
            this.bots.add(b);
            this.join(b);
            Thread.sleep(JOIN_MS);
        }
        final long joinBy = System.nanoTime() + 300_000_000_000L;
        for (final Bot b : this.bots) {
            while (b.player == null) {
                if (b.lost != null || System.nanoTime() > joinBy) {
                    throw new IllegalStateException("player " + b.index + " did not join: " + b.lost);
                }
                Thread.sleep(50L);
            }
        }
        System.out.println("load: " + PLAYERS + " players joined, folia=" + FOLIA + (FOLIA ? " region threads=" + FoliaSide.threads() + " grid exponent=" + FoliaSide.grid() : ""));
        this.scriptStart = System.nanoTime();
        try (BufferedWriter ticks = Files.newBufferedWriter(this.out.resolve("ticks.csv")); BufferedWriter players = Files.newBufferedWriter(this.out.resolve("players.csv"))) {
            ticks.write("start_ms,duration_ms,cpu_ms,region,world,players,entities,creatures,chunks,thread,bots\n");
            players.write("second,bot,role,ticks,steps,held,skipped,teleports,connected,x,z\n");
            this.sleepUntil(this.scriptStart + WARM * 1_000_000_000L);

            final Map<String, Long> cpuBefore = this.threadCpu();
            final long processBefore = processCpu(), gcBefore = gcMillis();
            final long[] sent = this.sent();
            final long[] tickBefore = this.bots.stream().mapToLong(b -> b.ticks).toArray(), stepBefore = this.bots.stream().mapToLong(b -> b.steps).toArray();
            this.spawners.clear();
            final long start = System.nanoTime();
            this.measureStart = start;
            for (int s = 1; s <= SECS; s++) {
                this.sleepUntil(start + s * 1_000_000_000L);
                for (final Bot b : this.bots) {
                    this.checkConnected(b);
                    players.write(String.format(Locale.ROOT, "%d,%d,%s,%d,%d,%d,%d,%d,%b,%.1f,%.1f%n", s, b.index, b.role, b.ticks, b.steps, b.held, b.skipped, b.teleports, b.lost == null, b.x, b.z));
                }
                this.flush(ticks);
            }
            this.measureEnd = System.nanoTime();
            final long[] ticked = this.bots.stream().mapToLong(b -> b.ticks).toArray(), stepped = this.bots.stream().mapToLong(b -> b.steps).toArray();
            for (int i = 0; i < PLAYERS; i++) {
                ticked[i] -= tickBefore[i];
                stepped[i] -= stepBefore[i];
            }
            final double secs = (this.measureEnd - start) / 1e9;
            final long process = processCpu() - processBefore;
            final Map<String, Long> cpuAfter = this.threadCpu();
            final long[] sentAfter = this.sent();
            Thread.sleep(500L); // region ticks that ended inside the window have logged by now
            this.flush(ticks);
            this.summary(secs, process, cpuBefore, cpuAfter, gcMillis() - gcBefore, sentAfter[0] - sent[0], sentAfter[1] - sent[1], ticked, stepped);
        }
        System.out.println("LOAD DONE");
    }

    private void summary(final double secs, final long process, final Map<String, Long> before, final Map<String, Long> after, final long gc, final long bytes, final long packets,
                         final long[] ticked, final long[] stepped) throws Exception {
        final long connected = this.bots.stream().filter(b -> b.lost == null).count();
        try (BufferedWriter w = Files.newBufferedWriter(this.out.resolve("summary.txt"))) {
            w.write("label " + System.getProperty("load.label", Bukkit.getName()) + "\nserver " + Bukkit.getName() + " " + Bukkit.getVersion() + "\nfolia " + FOLIA + "\n");
            if (FOLIA) {
                w.write("region_threads " + FoliaSide.threads() + "\ngrid_exponent " + FoliaSide.grid() + "\n");
            }
            w.write("players " + PLAYERS + "\nconnected " + connected + "\nseed " + SEED + "\nwarm " + WARM + "\nseconds " + secs + "\ncpus " + Runtime.getRuntime().availableProcessors() + "\n");
            w.write("script_errors " + this.errors.get() + "\nprocess_cpu_seconds " + process / 1e9 + "\ngc_ms " + gc + "\n");
            w.write("bytes_per_player_second " + bytes / secs / PLAYERS + "\npackets_per_player_second " + packets / secs / PLAYERS + "\n");
            w.write("spawner_blocks_active " + this.spawners.size() + "\nspawner_block_spawns " + this.spawners.values().stream().mapToInt(AtomicInteger::get).sum() + "\n");
            for (final Bot b : this.bots) {
                w.write(String.format(Locale.ROOT, "player %d %s tps %.2f steps_per_second %.2f held %d skipped %d teleports %d corrections %d %s%n", b.index, b.role, ticked[b.index] / secs,
                    stepped[b.index] / secs, b.held, b.skipped, b.teleports, b.positions.get() - b.teleports - 1, b.lost == null ? "connected" : "LOST: " + b.lost));
            }
            for (final Map.Entry<String, Long> e : after.entrySet()) {
                final double s = (e.getValue() - before.getOrDefault(e.getKey(), 0L)) / 1e9;
                if (s > 0.05) {
                    w.write(String.format(Locale.ROOT, "thread_cpu_seconds %.2f %s%n", s, e.getKey()));
                }
            }
            if (this.farm != null) {
                w.write(this.farm.report());
            }
            w.write(connected == PLAYERS && this.errors.get() == 0L ? "DONE\n" : "BAD: a player was lost or the script failed, do not use this run\n");
        }
    }

    private void sleepUntil(final long nano) throws InterruptedException {
        for (long left; (left = nano - System.nanoTime()) > 0L;) {
            TimeUnit.NANOSECONDS.sleep(left);
        }
    }

    private void flush(final BufferedWriter to) throws java.io.IOException {
        for (String row; (row = this.rows.poll()) != null;) {
            to.write(row);
            to.write('\n');
        }
    }

    private void checkConnected(final Bot b) {
        if (b.lost == null && (!b.connection.isConnected() || b.player.hasDisconnected())) {
            b.lost = b.connection.getDisconnectionDetails() == null ? "connection closed" : b.connection.getDisconnectionDetails().reason().getString();
            System.out.println("load: LOST player " + b.index + " (" + b.role + "): " + b.lost);
        }
    }

    private long[] sent() {
        return new long[] {this.bots.stream().mapToLong(b -> b.bytes.get()).sum(), this.bots.stream().mapToLong(b -> b.packets.get()).sum()};
    }

    private static long processCpu() {
        return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
    }

    private static long gcMillis() {
        long n = 0;
        for (final GarbageCollectorMXBean g : ManagementFactory.getGarbageCollectorMXBeans()) {
            n += Math.max(0L, g.getCollectionTime());
        }
        return n;
    }

    /** CPU time of the Java threads by kind. GC and compiler threads are only in the process total. */
    private Map<String, Long> threadCpu() {
        final Map<String, Long> ret = new TreeMap<>();
        for (final long id : this.threads.getAllThreadIds()) {
            final var info = this.threads.getThreadInfo(id);
            final long cpu = this.threads.getThreadCpuTime(id);
            if (info != null && cpu > 0L) {
                ret.merge(info.getThreadName().replaceAll("[0-9]+", "N"), cpu, Long::sum);
            }
        }
        return ret;
    }

    // ---------------------------------------------------------------- joining

    /** The same players as LabReplay for the same seed. load.slots picks other roles for small tests: 0-2 farm, 3-5 explore, 6-7 teleport, 8 Nether, 9 End. */
    private Bot role(final int i) {
        final Bot b = new Bot();
        b.index = i;
        b.rng = new Random(SEED * 1000003L + i * 7919L);
        final String slots = System.getProperty("load.slots");
        final int slot = slots == null ? i % 10 : Integer.parseInt(slots.split("\\.")[i % slots.split("\\.").length]);
        b.role = slot < 3 ? Role.FARM : slot < 6 ? Role.EXPLORE : slot < 8 ? Role.TELEPORT : slot == 8 ? Role.NETHER : Role.END;
        b.nextTeleport = TELEPORT_EVERY - i * 37L % TELEPORT_EVERY; // the first step > 0 at which LabReplay teleports this player
        b.angle = b.rng.nextDouble() * Math.PI * 2.0;
        b.dirX = Math.cos(b.angle);
        b.dirZ = Math.sin(b.angle);
        if (this.farm != null && i == 0) {
            b.role = Role.CHECK;
        }
        switch (b.role) {
            case CHECK -> {
                b.cx = FarmCheck.X + 9.5;
                b.cz = FarmCheck.Z + 0.5;
                b.fixedY = FarmCheck.SPAWNER_Y;
            }
            case FARM -> {
                final int[] f = FARMS[(i / 10 * 3 + slot) % FARMS.length];
                b.dim = f[0];
                b.cx = f[1] + (b.rng.nextDouble() - 0.5) * 32.0;
                b.cz = f[2] + (b.rng.nextDouble() - 0.5) * 32.0;
            }
            case EXPLORE -> {
                b.cx = b.dirX * 4000.0 + b.rng.nextInt(1000);
                b.cz = b.dirZ * 4000.0 + b.rng.nextInt(1000);
                b.clip = true;
            }
            case TELEPORT -> {
                b.cx = b.rng.nextInt(16000) - 8000;
                b.cz = b.rng.nextInt(16000) - 8000;
                b.clip = true;
            }
            case NETHER -> {
                b.dim = 1;
                b.cx = b.dirX * 600.0;
                b.cz = b.dirZ * 600.0;
            }
            case END -> {
                b.dim = 2;
                b.cx = b.dirX * 1500.0;
                b.cz = b.dirZ * 1500.0;
            }
        }
        return b;
    }

    private void join(final Bot b) {
        final World world = this.levels[b.dim].getWorld();
        final int cx = Mth.floor(b.cx) >> 4, cz = Mth.floor(b.cz) >> 4;
        // The callback runs on the thread that owns these chunks, and they stay loaded until it returns. A later task on the region
        // scheduler would not do: Folia keeps the region for it but lets the chunks unload.
        world.getChunksAtAsync(cx - 3, cz - 3, cx + 3, cz + 3, false, () -> {
            try {
                TickThread.ensureTickThread(this.levels[b.dim], cx, cz, "joining a player");
                this.place(b);
            } catch (final Throwable t) {
                b.lost = t.toString();
                this.getLogger().log(java.util.logging.Level.SEVERE, "join of player " + b.index, t);
            }
        });
    }

    /** On the thread that owns the spot. */
    private void place(final Bot b) throws Exception {
        final ServerLevel level = this.levels[b.dim];
        final double y = !Double.isNaN(b.fixedY) ? b.fixedY : b.dim == 0 ? surface(level, b.cx, b.cz) : 70.0;
        final LocalAddress address = new LocalAddress("load-" + b.index);
        final EventLoopGroupHolder local = EventLoopGroupHolder.local();
        b.connection = new Connection(PacketFlow.SERVERBOUND);
        final CountDownLatch accepted = new CountDownLatch(1);
        new ServerBootstrap().channel(local.serverChannelCls()).group(local.eventLoopGroup()).childHandler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(final Channel channel) {
                b.channel = channel;
                Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null);
                b.connection.configurePacketHandler(channel.pipeline());
                channel.pipeline().addLast("lab_tap", new Tap(b));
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
                if (msg instanceof ByteBuf buf) {
                    b.bytes.addAndGet(buf.readableBytes());
                }
                ReferenceCountUtil.release(msg);
            }
        }).connect(address).syncUninterruptibly();
        if (!accepted.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("player " + b.index + " did not connect");
        }
        b.channel.eventLoop().submit(() -> {}).get(); // Connection sets its channel after passing the active event on
        b.channel.eventLoop().submit(() -> b.connection.setupCompression(this.server.getCompressionThreshold(), true)).get();
        b.connection.setupOutboundProtocol(GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(this.server.registryAccess())));

        final GameProfile profile = new GameProfile(new UUID(0x1234L, 0x5678L + b.index), "Replay" + b.index);
        final CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        final ServerPlayer p = new ServerPlayer(this.server, level, profile, cookie.clientInformation());
        p.snapTo(b.cx, y, b.cz, 0.0F, 0.0F);
        if (FOLIA) {
            FoliaSide.register(b.connection); // the region ticks it from placeNewPlayer on
        }
        this.byPlayer.put(p, b);
        this.server.getPlayerList().placeNewPlayer(b.connection, p, cookie);
        if (!FOLIA) {
            this.server.getConnection().getConnections().add(b.connection); // ticked like any other connection
        }
        p.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
        p.setGameMode(GameType.SURVIVAL);
        p.getAbilities().invulnerable = true;
        p.getAbilities().mayfly = true;
        p.getAbilities().flying = true;
        p.onUpdateAbilities();
        p.getBukkitEntity().getScheduler().runAtFixedRate(this, t -> this.tick(b), () -> b.lost = "entity scheduler retired", 1L, 1L);
        b.player = p;
    }

    /** Sees every outgoing packet before it is encoded, on the event loop. Notes what a client must answer. */
    private static final class Tap extends ChannelOutboundHandlerAdapter {
        private final Bot b;

        Tap(final Bot b) {
            this.b = b;
        }

        @Override
        public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
            if (msg instanceof ClientboundKeepAlivePacket k) {
                this.b.acks.add(new ServerboundKeepAlivePacket(k.getId()));
            } else if (msg instanceof ClientboundPlayerPositionPacket pp) {
                this.b.unconfirmed.incrementAndGet();
                this.b.positions.incrementAndGet();
                this.b.acks.add(new ServerboundAcceptTeleportationPacket(pp.id(), pp.change().position().x, pp.change().position().y, pp.change().position().z, pp.change().yRot(), pp.change().xRot()));
            } else if (msg instanceof ClientboundChunkBatchFinishedPacket) {
                this.b.acks.add(new ServerboundChunkBatchReceivedPacket(25.0F));
            }
            if (msg instanceof Packet<?>) {
                this.b.packets.incrementAndGet();
            }
            super.write(ctx, msg, promise);
        }
    }

    // ---------------------------------------------------------------- the script, on the region that owns the player

    private void tick(final Bot b) {
        b.ticks++;
        try {
            this.answer(b);
            final long start = this.scriptStart;
            if (start == 0L || b.player == null) {
                return;
            }
            long due = (System.nanoTime() - start) / STEP_NS;
            if (due - b.step > MAX_STEPS) {
                b.skipped += due - b.step - MAX_STEPS;
                b.step = due - MAX_STEPS;
            }
            while (b.step < due && !b.moving && b.unconfirmed.get() == 0) {
                this.step(b);
                b.step++;
                b.steps++;
                // a client ends every tick with this; the server kicks for a second move without it
                b.player.connection.handleClientTickEnd(ServerboundClientTickEndPacket.INSTANCE);
            }
            b.x = b.player.getX();
            b.z = b.player.getZ();
        } catch (final Throwable t) {
            if (this.errors.getAndIncrement() < 20L) {
                this.getLogger().log(java.util.logging.Level.SEVERE, "script of player " + b.index + " (" + b.role + ")", t);
            }
        }
    }

    private void answer(final Bot b) {
        final var listener = b.player == null ? null : b.player.connection;
        Packet<?> ack;
        while (listener != null && (ack = b.acks.poll()) != null) {
            if (ack instanceof ServerboundAcceptTeleportationPacket t) {
                listener.handleAcceptTeleportPacket(t);
                b.unconfirmed.decrementAndGet();
            } else if (ack instanceof ServerboundKeepAlivePacket k) {
                listener.handleKeepAlive(k);
            } else if (ack instanceof ServerboundChunkBatchReceivedPacket c) {
                listener.handleChunkBatchReceived(c);
            }
        }
    }

    private void step(final Bot b) {
        final ServerPlayer p = b.player;
        final ServerLevel level = p.level();
        if (b.role == Role.TELEPORT && b.step >= b.nextTeleport) {
            b.nextTeleport += TELEPORT_EVERY; // also when skipped steps jumped over it
            b.cx = b.rng.nextInt(16000) - 8000;
            b.cz = b.rng.nextInt(16000) - 8000;
            b.moving = true;
            this.teleport(b, level.getWorld(), b.cx, b.cz);
            return;
        }
        final double x, z, oldX = b.cx, oldZ = b.cz;
        final float yaw;
        if (b.role == Role.FARM || b.role == Role.TELEPORT || b.role == Role.CHECK) { // walk a small circle
            b.angle += 0.1;
            x = b.cx + Math.cos(b.angle) * 2.5;
            z = b.cz + Math.sin(b.angle) * 2.5;
            yaw = (float) Math.toDegrees(b.angle);
        } else {
            x = b.cx + b.dirX * SPEED;
            z = b.cz + b.dirZ * SPEED;
            yaw = (float) Math.toDegrees(Math.atan2(-b.dirX, b.dirZ));
            if (level.getChunkIfLoaded(Mth.floor(x) >> 4, Mth.floor(z) >> 4) == null) {
                b.held++; // a client stops at the edge of the loaded world; the server would send it back
                return;
            }
            b.cx = x;
            b.cz = z;
        }
        if (b.clip) {
            final double ground = surface(level, x, z), from = p.getY();
            if (ground > from + MAX_RISE) { // a cliff: fly up beside it first. The server sends back a move of over 10 blocks, and would do so for ever
                b.cx = oldX;
                b.cz = oldZ;
                p.connection.handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(p.getX(), from + MAX_RISE, p.getZ(), yaw, 10.0F, false, false));
            } else {
                p.connection.handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(x, Math.max(ground, from - MAX_RISE), z, yaw, 10.0F, false, false));
            }
        } else {
            p.absSnapTo(x, p.getY(), z, yaw, 10.0F);
            p.connection.resetPosition();
            level.getChunkSource().move(p);
        }
    }

    /** Load the target, read its height on the region that owns it, then move from the region that owns the player. Same path on both servers. */
    private void teleport(final Bot b, final World world, final double x, final double z) {
        final int cx = Mth.floor(x) >> 4, cz = Mth.floor(z) >> 4;
        world.getChunkAtAsync(cx, cz, true, false, chunk -> { // on the thread that owns the target
            final ServerLevel level = this.levels[0];
            TickThread.ensureTickThread(level, cx, cz, "reading a teleport target");
            final Location to = new Location(world, x, surface(level, x, z), z);
            b.player.getBukkitEntity().getScheduler().run(this, t -> b.player.getBukkitEntity().teleportAsync(to).whenComplete((ok, error) -> {
                if (error != null || !Boolean.TRUE.equals(ok)) {
                    this.errors.incrementAndGet();
                    this.getLogger().severe("teleport of player " + b.index + " failed: " + error);
                }
                b.teleports++;
                b.moving = false;
            }), null);
        });
    }

    /** Highest ground around a spot. Neighbour chunks that are not loaded are left out: loading them here could reach into another region. */
    private static double surface(final ServerLevel level, final double x, final double z) {
        int y = level.getMinY();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                final int bx = Mth.floor(x) + dx, bz = Mth.floor(z) + dz;
                final var chunk = level.getChunkIfLoaded(bx >> 4, bz >> 4);
                if (chunk != null) {
                    y = Math.max(y, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, bx & 15, bz & 15));
                }
            }
        }
        return y + 1.2;
    }
}
