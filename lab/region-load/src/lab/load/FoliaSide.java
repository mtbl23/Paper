package lab.load;

import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.List;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** Everything that names a Folia class, so a Paper server never loads it. Region reads are for the thread that ticks the region. */
final class FoliaSide {
    record Region(long id, ServerLevel world, List<ServerPlayer> players, int entities, int chunks, int tickingChunks) {}

    private FoliaSide() {}

    static Region current() {
        final var data = TickRegionScheduler.getCurrentRegion().getData();
        final var world = TickRegionScheduler.getCurrentRegionizedWorldData();
        return new Region(data.id, data.world, world.getLocalPlayers(), world.getEntityCount(), world.getChunkCount(), world.getEntityTickingChunkCount());
    }

    static Iterable<Entity> entities() {
        return TickRegionScheduler.getCurrentRegionizedWorldData().getLocalEntities();
    }

    static void tickingEntities(final java.util.function.Consumer<Entity> to) {
        TickRegionScheduler.getCurrentRegionizedWorldData().forEachTickingEntity(to);
    }

    static void register(final Connection connection) {
        RegionizedServer.getInstance().addConnection(connection);
    }

    static int threads() {
        return TickRegions.getScheduler().getTotalThreadCount();
    }

    static int grid() {
        return TickRegions.getRegionChunkShift();
    }
}
