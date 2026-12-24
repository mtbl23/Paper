package lab.load;

import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Container;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.block.data.type.Hopper;
import org.bukkit.entity.EntityType;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.SpawnerSpawnEvent;
import org.bukkit.inventory.ItemStack;

/**
 * A small spawner farm and a hopper line, built in the air: zombies from a spawner block fall down a dark shaft onto a floor of hoppers
 * that carry the drops to one chest. Beside it three hoppers move a stack between two chests. Player 0 stands next to the spawner.
 */
final class FarmCheck implements Listener {
    static final int X = 3008, Z = 3008, FLOOR = 200, SPAWNER_Y = 238;
    private static final int LINE = X + 12, STACK = 64;
    private final RegionLoad plugin;
    private final World world;
    private final AtomicInteger spawned = new AtomicInteger(), died = new AtomicInteger();
    private volatile int loot, moved, ticks, movedAt;

    FarmCheck(final RegionLoad plugin, final World world) {
        this.plugin = plugin;
        this.world = world;
    }

    void build() throws Exception {
        Bukkit.getPluginManager().registerEvents(this, this.plugin);
        final var built = new java.util.concurrent.CompletableFuture<Void>();
        final int cx = X >> 4, cz = Z >> 4;
        this.world.getChunksAtAsync(cx - 2, cz - 2, cx + 2, cz + 2, false, () -> { // on the thread that owns these chunks
            try {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        this.world.addPluginChunkTicket(cx + dx, cz + dz, this.plugin); // stay loaded until player 0 is here
                    }
                }
                this.place();
                Bukkit.getRegionScheduler().runAtFixedRate(this.plugin, this.world, cx, cz, t -> this.watch(), 1L, 1L);
                built.complete(null);
            } catch (final Throwable t) {
                built.completeExceptionally(t);
            }
        });
        built.get(120, TimeUnit.SECONDS);
    }

    private void place() {
        for (int y = FLOOR; y <= SPAWNER_Y + 4; y++) {
            for (int dx = -5; dx <= 5; dx++) {
                for (int dz = -5; dz <= 5; dz++) {
                    final boolean wall = Math.abs(dx) == 5 || Math.abs(dz) == 5 || y == SPAWNER_Y + 4;
                    this.world.getBlockAt(X + dx, y, Z + dz).setType(wall ? Material.STONE : Material.AIR, false);
                }
            }
        }
        this.world.getBlockAt(X, FLOOR - 1, Z).setType(Material.CHEST, false);
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                this.hopper(X + dx, FLOOR, Z + dz, dx < 0 ? BlockFace.EAST : dx > 0 ? BlockFace.WEST : dz < 0 ? BlockFace.SOUTH : dz > 0 ? BlockFace.NORTH : BlockFace.DOWN);
            }
        }
        this.world.getBlockAt(X, SPAWNER_Y, Z).setType(Material.SPAWNER, false);
        final CreatureSpawner spawner = (CreatureSpawner) this.world.getBlockAt(X, SPAWNER_Y, Z).getState();
        spawner.setSpawnedType(EntityType.ZOMBIE);
        spawner.setMaxSpawnDelay(200); // a fixed delay, so that two servers can be compared
        spawner.setMinSpawnDelay(200);
        spawner.setDelay(200);
        spawner.update(true, false);

        this.world.getBlockAt(LINE, FLOOR + 3, Z).setType(Material.CHEST, false);
        this.hopper(LINE, FLOOR + 2, Z, BlockFace.EAST);
        this.hopper(LINE + 1, FLOOR + 2, Z, BlockFace.EAST);
        this.hopper(LINE + 2, FLOOR + 2, Z, BlockFace.DOWN);
        this.world.getBlockAt(LINE + 2, FLOOR + 1, Z).setType(Material.CHEST, false);
        ((Container) this.world.getBlockAt(LINE, FLOOR + 3, Z).getState(false)).getInventory().addItem(new ItemStack(Material.COBBLESTONE, STACK));
    }

    private void hopper(final int x, final int y, final int z, final BlockFace to) {
        final Hopper data = (Hopper) Material.HOPPER.createBlockData();
        data.setFacing(to);
        this.world.getBlockAt(x, y, z).setBlockData(data, false);
    }

    private void watch() {
        this.ticks++;
        if (this.ticks % 20 == 0) {
            this.loot = this.count(X, FLOOR - 1);
        }
        if (this.moved < STACK) {
            this.moved = this.count(LINE + 2, FLOOR + 1);
            this.movedAt = this.ticks;
        }
    }

    private int count(final int x, final int y) {
        int n = 0;
        for (final ItemStack i : ((Container) this.world.getBlockAt(x, y, Z).getState(false)).getInventory().getContents()) {
            n += i == null ? 0 : i.getAmount();
        }
        return n;
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpawn(final SpawnerSpawnEvent event) {
        if (event.getSpawner() != null && event.getSpawner().getX() == X && event.getSpawner().getZ() == Z) {
            this.spawned.incrementAndGet();
        }
    }

    @EventHandler
    public void onDeath(final EntityDeathEvent event) {
        final var at = event.getEntity().getLocation();
        if (at.getWorld() == this.world && Math.abs(at.getX() - X) < 6 && Math.abs(at.getZ() - Z) < 6 && at.getY() < FLOOR + 5) {
            this.died.incrementAndGet();
        }
    }

    String report() {
        return String.format(Locale.ROOT, "farm region_ticks %d%nfarm spawner_mobs %d (%.2f per 200 ticks)%nfarm mobs_killed_by_fall %d%nfarm drops_in_chest %d%nfarm hopper_line_moved %d of %d in %d ticks%n",
            this.ticks, this.spawned.get(), this.spawned.get() * 200.0 / Math.max(1, this.ticks), this.died.get(), this.loot, this.moved, STACK, this.movedAt);
    }
}
