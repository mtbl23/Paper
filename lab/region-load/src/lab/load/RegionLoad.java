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
    private static final int FIRST = Integer.getInteger("load.first", 0); // number of the first player: small tests can pick the players of a big run
    private static final long SEED = Long.getLong("load.seed", 1L);
    private static final int WARM = Integer.getInteger("load.warm", 120);
    private static final int SECS = Integer.getInteger("load.secs", 180);
    private static final int JOIN_MS = Integer.getInteger("load.join.ms", 250);
    private static final int TELEPORT_EVERY = Integer.getInteger("load.teleport.every", 600);
    private static final double SPEED = Double.parseDouble(System.getProperty("load.speed", "0.28")); // sprinting, blocks per step
    private static final int CATCH_UP = 2; // a player that is behind the script moves at most this many times faster until it is back on time
    private static final double MAX_RISE = 8.0; // blocks per step
    private static final int STALL_MS = Integer.getInteger("load.stall", 0); // tests only: every 40th tick of every player lasts this much longer
    private static final long STEP_NS = 50_000_000L;
    // machine areas like "0" or "0.2.6": every player walks at one of these, dealt out in turn; null: the usual roles
    private static final int[] CROWDS = System.getProperty("load.crowd") == null ? null
        : java.util.Arrays.stream(System.getProperty("load.crowd").split("\\.")).mapToInt(Integer::parseInt).toArray();
    private static final boolean TCP = !"local".equals(System.getProperty("load.wire")); // local: the old in-process connections, see README
    private static final boolean ENCRYPT = Boolean.getBoolean("load.encrypt"); // the network threads pay for encryption, see PaidCipher
    private static final boolean REAL = "real".equals(System.getProperty("load.encrypt")); // as with online-mode players; the clients decrypt
    private static final boolean VERIFY = Boolean.getBoolean("load.verify"); // the clients decode everything, see Verify
    private static final int CHURN = Integer.getInteger("load.churn", 0); // > 0: every so many seconds one player leaves and joins again
    private static final int PREGEN = Integer.getInteger("load.pregen", 0); // > 0: no players, only generate what the players of this many seconds see
    private static final int PREGEN_RADIUS = Integer.getInteger("load.pregen.radius", 12); // chunks, for view distance 10

    // {dimension, x, z}: the same machine areas as LabReplay
    private static final int[][] FARMS = {
        {0, 64, -1472}, {0, 704, 2240}, {0, -704, 64}, {0, 576, 2240}, {1, 64, 1088}, {0, 960, 2496}, {0, 320, 576}, {1, -1088, -192}, {2, 64, -64}
    };

    private enum Role { FARM, EXPLORE, TELEPORT, NETHER, END, CHECK }

    private static final class Bot implements Clients.Answers {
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
        // only the owning region touches these
        long step, lastDue; // script position; steps due at the last tick
        double lift; // extra height after a refused move
        // written by the owning region, read by the monitor
        volatile long ticks, steps, held, refused, teleports, teleportNanos;
        volatile double distance, behind; // blocks walked or flown (teleports left out); seconds behind the script
        volatile double x, z;
        volatile String lost;
        volatile boolean leaving, ended, sawReason, leftOver;
        final AtomicLong bytes = new AtomicLong(), packets = new AtomicLong();

        @Override
        public void keepAlive(final long id) {
            this.acks.add(new ServerboundKeepAlivePacket(id));
        }

        @Override
        public void position(final int id, final double px, final double py, final double pz, final float yRot, final float xRot) {
            this.unconfirmed.incrementAndGet();
            this.acks.add(new ServerboundAcceptTeleportationPacket(id, px, py, pz, yRot, xRot));
        }

        @Override
        public void chunkBatchFinished() {
            this.acks.add(new ServerboundChunkBatchReceivedPacket(25.0F));
        }

        @Override
        public void ended(final boolean disconnectPacket, final boolean leftOver) {
            this.sawReason = disconnectPacket;
            this.leftOver = leftOver;
            this.ended = true;
        }
    }

    private final List<Bot> bots = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<ServerPlayer, Bot> byPlayer = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> rows = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, long[]> creatures = new ConcurrentHashMap<>(); // region id -> {ticks until the next count, creatures, ticking entities, ticking creatures}
    private final ConcurrentHashMap<String, AtomicInteger> spawners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> refused = new ConcurrentHashMap<>();
    private final AtomicLong errors = new AtomicLong();
    private final com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final ThreadLocal<long[]> cpuStart = ThreadLocal.withInitial(() -> new long[1]);
    private final AtomicLong chunksLoaded = new AtomicLong(), chunksGenerated = new AtomicLong();
    private MinecraftServer server;
    private ServerLevel[] levels;
    private Path out;
    private java.lang.reflect.Field tickList; // Paper-family only: ServerLevel.entityTickList
    private volatile long scriptStart; // nanoTime of step 0; 0 while players are still joining
    private volatile long measureStart, measureEnd; // nanoTime
    private FarmCheck farm;
    private Clients clients;
    private Verify verify;
    private volatile int left, kicked, reasonsSeen; // load.churn
    private final ConcurrentLinkedQueue<Probe> probes = new ConcurrentLinkedQueue<>();

    /** One look at a player's outgoing queue. A task put in line behind everything already waiting for the network thread notes when it runs. */
    private static final class Probe {
        final int second;
        final long asked = System.nanoTime();
        volatile long ran, unsent;

        Probe(final int second) {
            this.second = second;
        }
    }

    private void probe(final Bot b, final int second) {
        final Probe probe = new Probe(second);
        this.probes.add(probe);
        try {
            b.channel.eventLoop().execute(() -> {
                final var waiting = b.channel.unsafe().outboundBuffer();
                probe.unsent = waiting == null ? 0L : waiting.totalPendingWriteBytes();
                probe.ran = System.nanoTime();
            });
        } catch (final java.util.concurrent.RejectedExecutionException e) {
            this.probes.remove(probe); // the server is stopping
        }
    }

    /** How long packets waited for the network thread, and the most that all players together had waiting for their sockets. */
    private String network() {
        final long now = System.nanoTime();
        final double[] delay = this.probes.stream().mapToDouble(p -> ((p.ran == 0L ? now : p.ran) - p.asked) / 1e6).sorted().toArray();
        final long[] unsent = new long[SECS + 1];
        this.probes.forEach(p -> unsent[p.second] += p.unsent);
        if (delay.length == 0) {
            return "";
        }
        return String.format(Locale.ROOT, "wire %s%nsend_delay_ms_p50 %.1f%nsend_delay_ms_p95 %.1f%nsend_delay_ms_max %.1f%nunsent_mb_max %.1f%n", TCP ? "tcp" : "local",
            delay[delay.length / 2], delay[(int) (delay.length * 0.95)], delay[delay.length - 1], java.util.Arrays.stream(unsent).max().getAsLong() / 1e6);
    }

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
        final int players, entities, chunks, tickingChunks;
        final StringBuilder who = new StringBuilder();
        if (FOLIA) {
            final FoliaSide.Region r = FoliaSide.current();
            region = r.id();
            world = r.world().dimension().identifier().getPath();
            players = r.players().size();
            entities = r.entities();
            chunks = r.chunks();
            tickingChunks = r.tickingChunks();
            for (final ServerPlayer p : r.players()) {
                this.who(who, p);
            }
        } else {
            region = 0L;
            world = "all";
            int e = 0, c = 0, t = 0;
            for (final ServerLevel level : this.levels) {
                e += level.moonrise$getEntityLookup().getEntityCount();
                c += level.moonrise$getLoadedChunks().size();
                t += level.moonrise$getEntityTickingChunks().size();
            }
            entities = e;
            chunks = c;
            tickingChunks = t;
            players = this.server.getPlayerList().getPlayers().size();
            for (final ServerPlayer p : this.server.getPlayerList().getPlayers()) {
                this.who(who, p);
            }
        }
        final long[] seen = this.creatures.computeIfAbsent(region, k -> new long[4]); // counted once a second, by the thread that owns them
        if (seen[0]-- <= 0L) {
            seen[0] = 19L;
            this.count(seen);
        }
        this.rows.add(String.format(Locale.ROOT, "%.3f,%.3f,%.3f,%d,%s,%d,%d,%d,%d,%d,%d,%d,%s,%s", (end - base) / 1e6 - event.getTickDuration(), event.getTickDuration(), cpu,
            region, world, players, entities, seen[1], chunks, seen[2], seen[3], tickingChunks, Thread.currentThread().getName().replace(',', '_'), who));
    }

    private void who(final StringBuilder to, final ServerPlayer p) {
        final Bot b = this.byPlayer.get(p);
        if (b != null) {
            to.append(to.isEmpty() ? "" : ";").append(b.index);
        }
    }

    private void count(final long[] to) {
        to[1] = to[2] = to[3] = 0L;
        final java.util.function.Consumer<Entity> all = e -> to[1] += e instanceof Mob ? 1 : 0;
        final java.util.function.Consumer<Entity> ticking = e -> {
            to[2]++;
            to[3] += e instanceof Mob ? 1 : 0;
        };
        if (FOLIA) {
            FoliaSide.entities().forEach(all);
            FoliaSide.tickingEntities(ticking);
            return;
        }
        try {
            for (final ServerLevel level : this.levels) {
                level.moonrise$getEntityLookup().getAll().forEach(all);
                ((net.minecraft.world.level.entity.EntityTickList) this.tickList.get(level)).forEach(ticking);
            }
        } catch (final IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @EventHandler
    public void onChunkLoad(final org.bukkit.event.world.ChunkLoadEvent event) {
        this.chunksLoaded.incrementAndGet();
        if (event.isNewChunk()) {
            this.chunksGenerated.incrementAndGet();
        }
    }

    /** The server sent a player back. */
    @EventHandler
    public void onRefused(final io.papermc.paper.event.player.PlayerFailMoveEvent event) {
        this.refused.computeIfAbsent(event.getFailReason().name(), k -> new AtomicInteger()).incrementAndGet();
        final Bot b = this.byPlayer.get(((org.bukkit.craftbukkit.entity.CraftPlayer) event.getPlayer()).getHandle());
        if (b != null) {
            b.refused++;
        }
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
        if (!FOLIA) {
            this.tickList = ServerLevel.class.getDeclaredField("entityTickList");
            this.tickList.setAccessible(true);
        }
        final CountDownLatch up = new CountDownLatch(1);
        Bukkit.getGlobalRegionScheduler().run(this, t -> { // first tick
            this.levels = new ServerLevel[] {this.server.overworld(), this.server.getLevel(Level.NETHER), this.server.getLevel(Level.END)};
            final World world = this.levels[0].getWorld();
            world.setGameRule(org.bukkit.GameRules.ADVANCE_TIME, false);
            world.setGameRule(org.bukkit.GameRules.ADVANCE_WEATHER, false);
            if ("false".equals(System.getProperty("load.locatorbar"))) {
                world.setGameRule(org.bukkit.GameRules.LOCATOR_BAR, false);
                this.getLogger().info("locator bar off");
            }
            world.setFullTime(18000L); // midnight: monsters spawn on the surface
            world.setStorm(false);
            up.countDown();
        });
        if (!up.await(300, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the server did not tick");
        }
        if (PREGEN > 0) {
            this.pregenerate();
            return;
        }
        if (Boolean.getBoolean("load.farm")) {
            this.farm = new FarmCheck(this, this.levels[0].getWorld());
            this.farm.build();
        }
        for (int i = 0; i < PLAYERS; i++) {
            final Bot b = this.role(i);
            this.bots.add(b);
            if (this.clients == null) {
                this.verify = VERIFY ? new Verify(GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(this.server.registryAccess())).codec(), client -> ((Bot) client).dim) : null;
                this.clients = new Clients(this.verify);
            }
            this.join(b);
            // one at a time: the servers never build two players at once, and building one is not thread-safe
            for (final long joinBy = System.nanoTime() + 300_000_000_000L; b.player == null; Thread.sleep(20L)) {
                if (b.lost != null || System.nanoTime() > joinBy) {
                    throw new IllegalStateException("player " + b.index + " did not join: " + b.lost);
                }
            }
            Thread.sleep(JOIN_MS);
        }
        System.out.println("load: " + PLAYERS + " players joined, folia=" + FOLIA + (FOLIA ? " region threads=" + FoliaSide.threads() + " grid exponent=" + FoliaSide.grid() : ""));
        this.scriptStart = System.nanoTime();
        try (BufferedWriter ticks = Files.newBufferedWriter(this.out.resolve("ticks.csv")); BufferedWriter players = Files.newBufferedWriter(this.out.resolve("players.csv"))) {
            ticks.write("start_ms,duration_ms,cpu_ms,region,world,players,entities,creatures,chunks,ticking_entities,ticking_creatures,ticking_chunks,thread,bots\n");
            players.write("second,bot,role,ticks,steps,distance,behind_s,held,refused,teleports,connected,x,z\n");
            this.sleepUntil(this.scriptStart + WARM * 1_000_000_000L);

            final Map<String, Long> cpuBefore = this.threadCpu();
            final long processBefore = processCpu(), gcBefore = gcMillis();
            final long[] sent = this.sent();
            final long loadedBefore = this.chunksLoaded.get(), generatedBefore = this.chunksGenerated.get();
            final List<Mark> before = this.bots.stream().map(Mark::of).toList();
            this.refused.clear();
            this.spawners.clear();
            final long start = System.nanoTime();
            this.measureStart = start;
            if (CHURN > 0) {
                final Thread churn = new Thread(this::churn, "load-churn");
                churn.setDaemon(true);
                churn.start();
            }
            final long[] decrypted = {this.clients.encryptedBytes.get(), this.clients.decryptedBytes.get(), this.clients.decryptNanos.get()};
            for (int s = 1; s <= SECS; s++) {
                this.sleepUntil(start + s * 1_000_000_000L);
                for (final Bot b : this.bots) {
                    this.checkConnected(b);
                    this.probe(b, s);
                    players.write(String.format(Locale.ROOT, "%d,%d,%s,%d,%d,%.1f,%.2f,%d,%d,%d,%b,%.1f,%.1f%n", s, b.index, b.role, b.ticks, b.steps, b.distance, b.behind, b.held, b.refused, b.teleports, b.lost == null, b.x, b.z));
                }
                this.flush(ticks);
            }
            this.measureEnd = System.nanoTime();
            final List<Mark> at = this.bots.stream().map(Mark::of).toList();
            final long loaded = this.chunksLoaded.get() - loadedBefore, generated = this.chunksGenerated.get() - generatedBefore;
            final double secs = (this.measureEnd - start) / 1e9;
            final long process = processCpu() - processBefore;
            final Map<String, Long> cpuAfter = this.threadCpu();
            final long[] sentAfter = this.sent();
            Thread.sleep(500L); // region ticks that ended inside the window have logged by now
            this.flush(ticks);
            this.clientDecryption = REAL ? String.format(Locale.ROOT, "client_decryption encrypted_mb %.1f decrypted_mb %.1f seconds %.2f (part of the thread load-clients)%n",
                (this.clients.encryptedBytes.get() - decrypted[0]) / 1e6, (this.clients.decryptedBytes.get() - decrypted[1]) / 1e6, (this.clients.decryptNanos.get() - decrypted[2]) / 1e9) : "";
            this.summary(secs, process, cpuBefore, cpuAfter, gcMillis() - gcBefore, sentAfter[0] - sent[0], sentAfter[1] - sent[1], before, at, loaded, generated);
        }
        System.out.println("LOAD DONE");
    }

    private String clientDecryption = "";

    /** Players leave, in turn thrown out by the server and by closing the connection, and the same player joins again. On a thread of its own. */
    private void churn() {
        try {
            for (int n = 0; ; n++) {
                Thread.sleep(CHURN * 1000L);
                if (this.measureEnd != 0L) {
                    return;
                }
                final Bot b = this.bots.get(n * 7 % PLAYERS);
                final boolean kick = n % 2 == 0;
                if (b.lost != null) {
                    continue; // reported at the end
                }
                b.leaving = true;
                if (kick) {
                    b.player.getBukkitEntity().getScheduler().run(this, t -> b.player.getBukkitEntity().kick(net.kyori.adventure.text.Component.text("churn")), null);
                } else {
                    this.clients.leave(b);
                }
                final long end = System.nanoTime() + 60_000_000_000L;
                while (this.server.getPlayerList().getPlayer(b.player.getUUID()) != null || kick && !b.ended) {
                    if (System.nanoTime() > end) {
                        throw new IllegalStateException("player " + b.index + " did not leave");
                    }
                    Thread.sleep(20L);
                }
                this.left++;
                if (kick) {
                    this.kicked++;
                    if (b.sawReason && !b.leftOver) {
                        this.reasonsSeen++;
                    }
                }
                Thread.sleep(500L);
                final Bot again = this.role(b.index);
                this.join(again);
                while (again.player == null) {
                    if (again.lost != null || System.nanoTime() > end) {
                        throw new IllegalStateException("player " + b.index + " did not join again: " + again.lost);
                    }
                    Thread.sleep(20L);
                }
                this.bots.set(b.index, again);
            }
        } catch (final Throwable t) {
            this.errors.incrementAndGet();
            this.getLogger().log(java.util.logging.Level.SEVERE, "churn", t);
        }
    }

    /** Generate and save every chunk that the scripted players come near in PREGEN seconds, so that a later run on the saved world only loads. */
    private void pregenerate() throws Exception {
        final List<java.util.LinkedHashSet<Long>> want = List.of(new java.util.LinkedHashSet<>(), new java.util.LinkedHashSet<>(), new java.util.LinkedHashSet<>());
        for (int i = 0; i < PLAYERS; i++) {
            final Bot b = this.role(i);
            final java.util.Set<Long> to = want.get(b.dim);
            around(to, b.cx, b.cz);
            if (b.role == Role.TELEPORT) {
                for (long step = b.nextTeleport; step <= PREGEN * 20L; step += TELEPORT_EVERY) { // the same draws as in step()
                    final double x = b.rng.nextInt(16000) - 8000, z = b.rng.nextInt(16000) - 8000;
                    around(to, x, z);
                }
            } else if (b.role != Role.FARM) {
                final double length = PREGEN * 20.0 * SPEED;
                for (double at = 0.0; at <= length; at += 8.0) {
                    around(to, b.cx + b.dirX * at, b.cz + b.dirZ * at);
                }
            }
        }
        final int total = want.stream().mapToInt(java.util.Set::size).sum();
        final java.util.concurrent.Semaphore room = new java.util.concurrent.Semaphore(Integer.getInteger("load.pregen.pending", 256));
        final int most = room.availablePermits();
        final AtomicLong done = new AtomicLong(), bad = new AtomicLong();
        final long start = System.nanoTime();
        System.out.println("pregen: " + total + " chunks");
        for (int d = 0; d < want.size(); d++) {
            final World world = this.levels[d].getWorld();
            for (final long key : want.get(d)) {
                room.acquire();
                world.getChunkAtAsync((int) key, (int) (key >> 32), true).whenComplete((chunk, error) -> {
                    if (chunk == null || error != null) {
                        bad.incrementAndGet();
                    }
                    final long n = done.incrementAndGet();
                    if (n % 5000L == 0L) {
                        System.out.println("pregen: " + n + " of " + total + " after " + (System.nanoTime() - start) / 1_000_000_000L + " s");
                    }
                    room.release();
                });
            }
        }
        room.acquire(most);
        if (bad.get() > 0L) {
            throw new IllegalStateException(bad.get() + " chunks failed");
        }
        Files.writeString(this.out.resolve("summary.txt"), "pregenerated " + total + "\nnew " + this.chunksGenerated.get() + "\nseconds " + (System.nanoTime() - start) / 1_000_000_000L + "\nDONE\n");
        System.out.println("LOAD DONE");
    }

    private static void around(final java.util.Set<Long> to, final double x, final double z) {
        final int cx = Mth.floor(x) >> 4, cz = Mth.floor(z) >> 4;
        for (int dz = -PREGEN_RADIUS; dz <= PREGEN_RADIUS; dz++) {
            for (int dx = -PREGEN_RADIUS; dx <= PREGEN_RADIUS; dx++) {
                to.add((cx + dx) & 0xFFFFFFFFL | (long) (cz + dz) << 32);
            }
        }
    }

    private void summary(final double secs, final long process, final Map<String, Long> before, final Map<String, Long> after, final long gc, final long bytes, final long packets,
                         final List<Mark> from, final List<Mark> to, final long loaded, final long generated) throws Exception {
        final long connected = this.bots.stream().filter(b -> b.lost == null).count();
        try (BufferedWriter w = Files.newBufferedWriter(this.out.resolve("summary.txt"))) {
            w.write("label " + System.getProperty("load.label", Bukkit.getName()) + "\nserver " + Bukkit.getName() + " " + Bukkit.getVersion() + "\nfolia " + FOLIA + "\n");
            if (FOLIA) {
                w.write("region_threads " + FoliaSide.threads() + "\ngrid_exponent " + FoliaSide.grid() + "\n");
            }
            w.write("players " + PLAYERS + "\nconnected " + connected + "\nseed " + SEED + "\nwarm " + WARM + "\nseconds " + secs + "\ncpus " + Runtime.getRuntime().availableProcessors() + "\n");
            final Map<Object, Integer> perLoop = new java.util.IdentityHashMap<>();
            this.bots.stream().filter(b -> b.channel != null).forEach(b -> perLoop.merge(b.channel.eventLoop(), 1, Integer::sum));
            w.write("encrypt " + (ENCRYPT ? com.velocitypowered.natives.util.Natives.cipher.getLoadedVariant() + ", bytes since the start " + PaidCipher.BYTES.get() : REAL ? "real, " + cipher() : "off") + "\n" + this.clientDecryption);
            if (this.verify != null) {
                w.write(this.verify.report(this.out));
            }
            if (CHURN > 0) {
                w.write("left_and_joined_again " + this.left + "\nkicked " + this.kicked + "\nkicked_with_the_reason_as_last_packet " + this.reasonsSeen + "\n");
            }
            w.write("players_per_network_thread " + perLoop.values() + "\n");
            w.write("script_errors " + this.errors.get() + "\nprocess_cpu_seconds " + process / 1e9 + "\ngc_ms " + gc + "\n");
            w.write("bytes_per_player_second " + bytes / secs / PLAYERS + "\npackets_per_player_second " + packets / secs / PLAYERS + "\n");
            w.write(this.network());
            w.write("chunks_loaded_per_second " + loaded / secs + "\nchunks_generated_per_second " + generated / secs + "\nmoves_refused " + this.refused + "\n");
            w.write("spawner_blocks_active " + this.spawners.size() + "\nspawner_block_spawns " + this.spawners.values().stream().mapToInt(AtomicInteger::get).sum() + "\n");
            for (final Bot b : this.bots) {
                final Mark f = from.get(b.index), t = to.get(b.index);
                final long teleports = t.teleports - f.teleports;
                w.write(String.format(Locale.ROOT, "player %d %s tps %.2f steps_per_second %.2f distance_per_second %.2f behind_start %.2f behind_end %.2f held_ticks %d refused %d teleports %d teleport_seconds %.2f %s%n",
                    b.index, b.role, (t.ticks - f.ticks) / secs, (t.steps - f.steps) / secs, (t.distance - f.distance) / secs, f.behind, t.behind, t.held - f.held, t.refused - f.refused,
                    teleports, teleports == 0L ? 0.0 : (t.teleportNanos - f.teleportNanos) / 1e9 / teleports, b.lost == null ? "connected" : "LOST: " + b.lost));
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

    /** What encrypts the outgoing data: our builds say so themselves, on others it is Velocity's cipher. */
    private static String cipher() {
        final String usual = com.velocitypowered.natives.util.Natives.cipher.getLoadedVariant();
        try {
            final Class<?> lanes = Class.forName("io.papermc.paper.network.CipherLanes");
            return lanes.getMethod("describe").invoke(null) + ", since the start: " + lanes.getMethod("statistics").invoke(null) + ", else " + usual;
        } catch (final ReflectiveOperationException e) {
            return usual;
        }
    }

    /** A player's running totals at one moment. */
    private record Mark(long ticks, long steps, long held, long refused, long teleports, long teleportNanos, double distance, double behind) {
        static Mark of(final Bot b) {
            return new Mark(b.ticks, b.steps, b.held, b.refused, b.teleports, b.teleportNanos, b.distance, b.behind);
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
        if (!b.leaving && b.lost == null && (!b.connection.isConnected() || b.player.hasDisconnected())) {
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
        final int who = i + FIRST;
        b.rng = new Random(SEED * 1000003L + who * 7919L);
        final String slots = System.getProperty("load.slots");
        final int slot = slots == null ? who % 10 : Integer.parseInt(slots.split("\\.")[i % slots.split("\\.").length]);
        b.role = CROWDS != null || slot < 3 ? Role.FARM : slot < 6 ? Role.EXPLORE : slot < 8 ? Role.TELEPORT : slot == 8 ? Role.NETHER : Role.END;
        b.nextTeleport = TELEPORT_EVERY - who * 37L % TELEPORT_EVERY; // the first step > 0 at which LabReplay teleports this player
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
                final int[] f = FARMS[CROWDS != null ? CROWDS[i % CROWDS.length] : (who / 10 * 3 + slot) % FARMS.length];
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
        // the same event loops, socket options and first handler as ServerConnectionListener
        final java.net.SocketAddress address = TCP ? new java.net.InetSocketAddress("127.0.0.1", 0) : new LocalAddress("load-" + b.index);
        final EventLoopGroupHolder loops = TCP ? EventLoopGroupHolder.remote(address, true) : EventLoopGroupHolder.local();
        b.connection = new Connection(PacketFlow.SERVERBOUND);
        final byte[] key = REAL ? new byte[16] : null;
        if (REAL) {
            java.util.concurrent.ThreadLocalRandom.current().nextBytes(key);
        }
        final CountDownLatch accepted = new CountDownLatch(1);
        final Channel listening = new ServerBootstrap().channel(loops.serverChannelCls()).group(loops.eventLoopGroup()).childHandler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(final Channel channel) {
                b.channel = channel;
                if (TCP) {
                    channel.config().setOption(io.netty.channel.ChannelOption.TCP_NODELAY, true);
                    channel.pipeline().addFirst(new io.netty.handler.flush.FlushConsolidationHandler());
                }
                Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null);
                b.connection.configurePacketHandler(channel.pipeline());
                // what a real login leaves behind: the decoder waits for the play protocol that placeNewPlayer sets
                channel.pipeline().replace(net.minecraft.network.HandlerNames.DECODER, net.minecraft.network.HandlerNames.INBOUND_CONFIG, new net.minecraft.network.UnconfiguredPipelineHandler.Inbound());
                if (!TCP) {
                    channel.pipeline().addLast("lab_tap", new Tap(b));
                }
                channel.pipeline().addLast("lab_ready", new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelActive(final ChannelHandlerContext ctx) {
                        accepted.countDown();
                    }
                });
            }
        }).bind(address).syncUninterruptibly().channel();
        if (TCP) {
            this.clients.connect((java.net.InetSocketAddress) listening.localAddress(), b.bytes, b.packets, b, key);
        } else {
            new Bootstrap().channel(loops.channelCls()).group(loops.eventLoopGroup()).handler(new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
                    if (msg instanceof ByteBuf buf) {
                        b.bytes.addAndGet(buf.readableBytes());
                    }
                    ReferenceCountUtil.release(msg);
                }
            }).connect(address).syncUninterruptibly();
        }
        if (!accepted.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("player " + b.index + " did not connect");
        }
        if (TCP) {
            listening.close(); // one player per port
            // the listener and the player each took the next event loop, so with 4 loops only every second one got players;
            // a real server has one listener: go round until the next player gets the loop after this one
            if (loops.eventLoopGroup() instanceof io.netty.util.concurrent.MultithreadEventExecutorGroup group) {
                for (int i = 1; i < group.executorCount(); ++i) {
                    group.next();
                }
            }
        }
        b.channel.eventLoop().submit(() -> {}).get(); // Connection sets its channel after passing the active event on
        if (ENCRYPT) { // as in a login: before the compression
            b.channel.eventLoop().submit(() -> b.channel.pipeline().addBefore(net.minecraft.network.HandlerNames.PREPENDER, net.minecraft.network.HandlerNames.ENCRYPT, new net.minecraft.network.CipherEncoder(new PaidCipher()))).get();
        }
        if (REAL) { // the server's own way, before the first byte is sent
            b.channel.eventLoop().submit(() -> {
                b.connection.setEncryptionKey(new javax.crypto.spec.SecretKeySpec(key, "AES"));
                return null;
            }).get();
        }
        b.channel.eventLoop().submit(() -> b.connection.setupCompression(this.server.getCompressionThreshold(), true)).get();
        b.connection.setupOutboundProtocol(GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(this.server.registryAccess())));

        final GameProfile profile = new GameProfile(new UUID(0x1234L, 0x5678L + b.index), "Replay" + b.index);
        final CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        final ServerPlayer p = new ServerPlayer(this.server, level, profile, cookie.clientInformation());
        p.snapTo(b.cx, y, b.cz, 0.0F, 0.0F);
        this.byPlayer.put(p, b);
        this.server.getPlayerList().placeNewPlayer(b.connection, p, cookie);
        if (FOLIA) {
            FoliaSide.register(b.connection); // only now: the global tick would tick a connection that is still joining, on the wrong thread
        } else {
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
                this.b.keepAlive(k.getId());
            } else if (msg instanceof ClientboundPlayerPositionPacket pp) {
                this.b.position(pp.id(), pp.change().position().x, pp.change().position().y, pp.change().position().z, pp.change().yRot(), pp.change().xRot());
            } else if (msg instanceof ClientboundChunkBatchFinishedPacket) {
                this.b.chunkBatchFinished();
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
        if (STALL_MS > 0 && b.ticks % 40L == 0L) { // tests only: a slow tick
            java.util.concurrent.locks.LockSupport.parkNanos(STALL_MS * 1_000_000L);
        }
        try {
            this.answer(b);
            final long start = this.scriptStart;
            if (start == 0L || b.player == null) {
                return;
            }
            final long due = (System.nanoTime() - start) / STEP_NS;
            // Steps are never dropped: a player that could not move (terrain, teleport, slow ticks) catches up, and what is left is reported.
            long budget = Math.min(due - b.step, CATCH_UP * (due - b.lastDue) + 1L);
            b.lastDue = due;
            final net.minecraft.world.phys.Vec3 at = b.player.position();
            for (int packet = 1; budget > 0L && !b.moving && b.unconfirmed.get() == 0; packet++) {
                final Result result = this.step(b, at, packet);
                // a client ends every tick with this; the server kicks for a second move without it
                b.player.connection.handleClientTickEnd(ServerboundClientTickEndPacket.INSTANCE);
                if (result == Result.WAIT) {
                    break;
                }
                if (result == Result.DONE) {
                    b.step++;
                    b.steps++;
                    budget--;
                }
            }
            b.behind = (due - b.step) * (STEP_NS / 1e9);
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

    /** DONE: the step is over. RISE: flew up a cliff, the step is still to do. WAIT: try the same step again next tick. */
    private enum Result { DONE, RISE, WAIT }

    /** One script step. tickStart: where the player was when this server tick began; packet: how many moves this tick has had, with this one. */
    private Result step(final Bot b, final net.minecraft.world.phys.Vec3 tickStart, final int packet) {
        final ServerPlayer p = b.player;
        final ServerLevel level = p.level();
        if (b.role == Role.TELEPORT && b.step >= b.nextTeleport) {
            b.nextTeleport += TELEPORT_EVERY; // also when skipped steps jumped over it
            b.cx = b.rng.nextInt(16000) - 8000;
            b.cz = b.rng.nextInt(16000) - 8000;
            b.moving = true;
            this.teleport(b, level.getWorld(), b.cx, b.cz);
            return Result.DONE;
        }
        final double x, z;
        final float yaw;
        if (b.role == Role.FARM || b.role == Role.TELEPORT || b.role == Role.CHECK) { // walk a small circle
            final double angle = b.angle + 0.1;
            x = b.cx + Math.cos(angle) * 2.5;
            z = b.cz + Math.sin(angle) * 2.5;
            yaw = (float) Math.toDegrees(angle);
        } else {
            x = b.cx + b.dirX * SPEED;
            z = b.cz + b.dirZ * SPEED;
            yaw = (float) Math.toDegrees(Math.atan2(-b.dirX, b.dirZ));
        }
        final double ground = b.clip ? surface(level, x, z) : 0.0;
        if (Double.isNaN(ground) || level.getChunkIfLoaded(Mth.floor(x) >> 4, Mth.floor(z) >> 4) == null) {
            b.held++; // a client stops at the edge of the loaded world
            return Result.WAIT;
        }
        final double fromX = p.getX(), fromZ = p.getZ();
        if (b.clip) {
            final double fromY = p.getY(), wantY = ground + b.lift;
            final boolean rise = wantY > fromY + MAX_RISE; // a cliff: fly up beside it first
            final double toX = rise ? fromX : x, toZ = rise ? fromZ : z, toY = rise ? fromY + MAX_RISE : Math.max(wantY, fromY - MAX_RISE);
            // The server refuses a tick that ends over 10 blocks from where it began, times the number of moves when that is 5 or less.
            final double reach = packet <= 5 ? 9.0 * packet : 9.0;
            if (tickStart.distanceToSqr(toX, toY, toZ) > reach * reach) {
                return Result.WAIT;
            }
            // The server also refuses a move with any chunk within 3 blocks of the way not loaded.
            if (!level.areChunksLoadedForMove(p.getBoundingBox().expandTowards(toX - fromX, toY - fromY, toZ - fromZ))) {
                b.held++;
                return Result.WAIT;
            }
            p.connection.handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(toX, toY, toZ, yaw, 10.0F, false, false));
            if (Math.abs(p.getX() - toX) > 1.0E-4 || Math.abs(p.getY() - toY) > 1.0E-4 || Math.abs(p.getZ() - toZ) > 1.0E-4) {
                b.lift = Math.min(b.lift + 2.0, 32.0); // refused: the script stays where the player is, and tries a little higher
                return Result.WAIT;
            }
            if (rise) {
                return Result.RISE;
            }
            b.lift = 0.0;
        } else {
            p.absSnapTo(x, p.getY(), z, yaw, 10.0F);
            p.connection.resetPosition();
            level.getChunkSource().move(p);
        }
        // only now, so that a step that did not happen leaves the script where the player is
        if (b.role == Role.EXPLORE || b.role == Role.NETHER || b.role == Role.END) {
            b.cx = x;
            b.cz = z;
        } else {
            b.angle += 0.1;
        }
        b.distance += Math.hypot(x - fromX, z - fromZ);
        return Result.DONE;
    }

    /**
     * Load the target, read its height on the region that owns it, then move from the region that owns the player. Same path on both
     * servers. The load is urgent, as in the servers' own teleports: at normal priority it waits behind the terrain of every explorer.
     */
    private void teleport(final Bot b, final World world, final double x, final double z) {
        final long asked = System.nanoTime();
        final int cx = Mth.floor(x) >> 4, cz = Mth.floor(z) >> 4;
        // the 3x3 chunks, so that the height is right at a chunk border too
        world.getChunksAtAsync(cx - 1, cz - 1, cx + 1, cz + 1, true, () -> { // on the thread that owns the target
            try {
                final ServerLevel level = this.levels[0];
                TickThread.ensureTickThread(level, cx, cz, "reading a teleport target");
                final Location to = new Location(world, x, surface(level, x, z), z);
                b.player.getBukkitEntity().getScheduler().run(this, t -> b.player.getBukkitEntity().teleportAsync(to).whenComplete((ok, error) -> {
                    if (error != null || !Boolean.TRUE.equals(ok)) {
                        this.failed(b, "teleport", error);
                    }
                    b.teleportNanos += System.nanoTime() - asked;
                    b.teleports++;
                    b.moving = false;
                }), () -> this.failed(b, "teleport, player gone", null));
            } catch (final Throwable t) {
                this.failed(b, "teleport", t);
            }
        });
    }

    private void failed(final Bot b, final String what, final Throwable why) {
        this.errors.incrementAndGet();
        this.getLogger().log(java.util.logging.Level.SEVERE, what + " of player " + b.index + " failed", why);
    }

    /** Highest ground around a spot, or NaN when a chunk there is not loaded. Never loads: that could reach into another region. */
    private static double surface(final ServerLevel level, final double x, final double z) {
        int y = level.getMinY();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                final int bx = Mth.floor(x) + dx, bz = Mth.floor(z) + dz;
                final var chunk = level.getChunkIfLoaded(bx >> 4, bz >> 4);
                if (chunk == null) {
                    return Double.NaN;
                }
                y = Math.max(y, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, bx & 15, bz & 15));
            }
        }
        return y + 1.2;
    }
}
