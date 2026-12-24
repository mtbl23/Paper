package lab.genhash;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Lab only: generates a fixed set of chunks on one thread, writes one hash line per chunk, then stops the server. */
public final class GenHashPlugin extends JavaPlugin implements Listener {

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void onLoad(final ServerLoadEvent event) {
        final List<Driver.Target> targets = new ArrayList<>();
        final World.Environment[] environments = {World.Environment.NORMAL, World.Environment.NETHER, World.Environment.THE_END};
        for (final String seed : System.getProperty("genhash.seeds", "1,-7046029254386353131").split(",")) {
            for (final World.Environment environment : environments) {
                final String dim = environment.name().toLowerCase(java.util.Locale.ROOT);
                if (!System.getProperty("genhash.dims", "normal,nether,the_end").contains(dim)) {
                    continue;
                }
                final String name = "gen_" + seed.replace('-', 'm') + "_" + dim;
                final World world = new WorldCreator(name).environment(environment).seed(Long.parseLong(seed)).createWorld();
                targets.add(new Driver.Target(name, ((CraftWorld)world).getHandle()));
            }
        }

        final Thread thread = new Thread(() -> {
            int code = 0;
            try {
                new Driver(Path.of(System.getProperty("genhash.out", "genhash.txt"))).run(targets);
            } catch (final Throwable thr) {
                thr.printStackTrace();
                code = 1;
            }
            System.out.flush();
            if (jdk.jfr.FlightRecorder.isInitialized()) {
                jdk.jfr.FlightRecorder.getFlightRecorder().getRecordings().forEach(jdk.jfr.Recording::stop); // halt skips the dump
            }
            Runtime.getRuntime().halt(code); // worlds are throwaway
        }, "genhash driver");
        thread.start();
    }
}
