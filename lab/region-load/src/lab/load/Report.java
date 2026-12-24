package lab.load;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * java -cp RegionLoad.jar lab.load.Report [-v] &lt;run dir&gt;...   One line per run, then the mean of the runs with the same label and player count.
 * Everything is per player: a player's ticks are the ticks of the region that player was in (on Paper, of the server).
 */
public final class Report {
    private static final int BUCKET_MS = 5000;

    private static final class Player {
        final List<Double> ms = new ArrayList<>();
        int[] perBucket;
        String role = "?";
        double distance, behind, teleports, teleportSeconds;
    }

    private record Run(String label, int players, double[] numbers) {}

    // at least 19 TPS, player time at 19 TPS, median and lowest TPS, tick ms p50 and p95 of the median player, p95 of the worst player, over 50 ms, cores, CPU seconds, regions with players at a time
    private static final String[] HEAD = {"pl>=19tps%", "time>=19%", "tps_med", "tps_min", "p50_med", "p95_med", "p95_worst", "ticks>50ms%", "cores", "cpu_s", "regions"};
    // work done: blocks per second of an explorer (5.6 when on time), seconds behind the script at the end (mean explorer, worst player), teleports per player and their mean
    // length, chunks loaded and generated per second, and what was ticked per second, summed over the regions
    private static final String[] WORK = {"expl_blk/s", "expl_behind", "worst_behind", "teleports", "tele_s", "chunks/s", "newchunks/s", "entity_t/s", "creature_t/s", "chunk_t/s"};

    public static void main(final String[] args) throws Exception {
        final boolean verbose = args.length > 0 && args[0].equals("-v");
        final Map<String, List<Run>> groups = new TreeMap<>();
        System.out.printf("%-34s%-20s%8s", "run", "label", "players");
        final List<Run> shown = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        for (final String h : HEAD) {
            System.out.printf("%12s", h);
        }
        System.out.println();
        boolean bad = false;
        for (int i = verbose ? 1 : 0; i < args.length; i++) {
            final Path dir = Path.of(args[i]);
            final Run run = Files.exists(dir.resolve("summary.txt")) ? read(dir, verbose) : null;
            if (run == null) {
                System.out.println(dir.getFileName() + ": BAD RUN, left out (a player was lost, the script failed, or the run did not finish)");
                bad = true;
                continue;
            }
            line(dir.getFileName().toString(), run, 0, HEAD.length);
            shown.add(run);
            names.add(dir.getFileName().toString());
            groups.computeIfAbsent(String.format("%05d %s", run.players, run.label), k -> new ArrayList<>()).add(run);
        }
        System.out.println();
        for (final List<Run> runs : groups.values()) {
            final double[] mean = new double[HEAD.length + WORK.length];
            for (final Run r : runs) {
                for (int i = 0; i < mean.length; i++) {
                    mean[i] += r.numbers[i] / runs.size();
                }
            }
            final Run all = new Run(runs.get(0).label, runs.get(0).players, mean);
            line("MEAN of " + runs.size(), all, 0, HEAD.length);
            shown.add(all);
            names.add("MEAN of " + runs.size());
        }
        System.out.printf("%n%-34s%-20s%8s", "work done", "label", "players");
        for (final String h : WORK) {
            System.out.printf("%13s", h);
        }
        System.out.println();
        for (int i = 0; i < shown.size(); i++) {
            line(names.get(i), shown.get(i), HEAD.length, HEAD.length + WORK.length);
        }
        System.exit(bad ? 1 : 0);
    }

    private static void line(final String name, final Run run, final int from, final int to) {
        System.out.printf("%-34s%-20s%8d", name, run.label, run.players);
        for (int i = from; i < to; i++) {
            System.out.printf(Locale.ROOT, from == 0 ? "%12.2f" : "%13.2f", run.numbers[i]);
        }
        System.out.println();
    }

    private static Run read(final Path dir, final boolean verbose) throws Exception {
        final Map<String, String> s = new HashMap<>();
        final Map<Integer, Player> players = new TreeMap<>();
        boolean done = false;
        for (final String l : Files.readAllLines(dir.resolve("summary.txt"))) {
            final String[] p = l.split(" ", 2);
            done |= l.equals("DONE");
            if (p[0].equals("player")) {
                final String[] q = p[1].split(" ");
                final Player player = new Player();
                player.role = q[1];
                player.distance = value(q, "distance_per_second");
                player.behind = value(q, "behind_end");
                player.teleports = value(q, "teleports");
                player.teleportSeconds = value(q, "teleport_seconds");
                players.put(Integer.parseInt(q[0]), player);
            } else if (p.length == 2) {
                s.putIfAbsent(p[0], p[1]);
            }
        }
        if (!done) {
            return null;
        }
        final double seconds = Double.parseDouble(s.get("seconds"));
        final int buckets = (int) (seconds * 1000 / BUCKET_MS);
        players.values().forEach(p -> p.perBucket = new int[buckets]);
        final Map<String, List<Double>> regions = new TreeMap<>();
        final Map<Integer, java.util.Set<String>> together = new HashMap<>(); // regions with players, per bucket
        long late = 0, all = 0;
        final double[] ticked = new double[3];
        try (var lines = Files.lines(dir.resolve("ticks.csv"))) {
            for (final String l : (Iterable<String>) lines.skip(1)::iterator) {
                final String[] c = l.split(",", -1);
                for (int i = 0; i < 3; i++) {
                    ticked[i] += Double.parseDouble(c[9 + i]);
                }
                if (c[13].isEmpty()) {
                    continue;
                }
                final double start = Double.parseDouble(c[0]), ms = Double.parseDouble(c[1]);
                final String[] who = c[13].split(";");
                regions.computeIfAbsent(c[3] + " " + c[4], k -> new ArrayList<>()).add(ms);
                together.computeIfAbsent((int) Math.floor((start + ms) / BUCKET_MS), k -> new java.util.HashSet<>()).add(c[3]);
                for (final String w : who) {
                    final Player p = players.get(Integer.parseInt(w));
                    p.ms.add(ms);
                    final int b = (int) Math.floor((start + ms) / BUCKET_MS); // by end: every logged tick ended inside the window
                    if (b >= 0 && b < buckets) {
                        p.perBucket[b]++;
                    }
                    all++;
                    late += ms > 50.0 ? 1 : 0;
                }
            }
        }
        final int n = players.size();
        final double[] tps = new double[n], p50 = new double[n], p95 = new double[n];
        int i = 0, fast = 0;
        long fastTime = 0;
        for (final Map.Entry<Integer, Player> e : players.entrySet()) {
            final Player p = e.getValue();
            final double[] ms = p.ms.stream().mapToDouble(d -> d).sorted().toArray();
            tps[i] = ms.length / seconds;
            p50[i] = at(ms, 0.5);
            p95[i] = at(ms, 0.95);
            fast += tps[i] >= 19.0 ? 1 : 0;
            fastTime += Arrays.stream(p.perBucket).filter(t -> t >= 19 * BUCKET_MS / 1000).count();
            if (verbose) {
                System.out.printf(Locale.ROOT, "    player %3d %-9s tps %5.2f  tick p50 %7.2f  p95 %7.2f ms  %5.2f blocks/s  %6.2f s behind  %.0f teleports of %.2f s%n", e.getKey(), p.role, tps[i], p50[i], p95[i],
                    p.distance, p.behind, p.teleports, p.teleportSeconds);
            }
            i++;
        }
        if (verbose) {
            regions.entrySet().stream().sorted(Comparator.comparingInt(e -> -e.getValue().size())).limit(12).forEach(e -> {
                final double[] ms = e.getValue().stream().mapToDouble(d -> d).sorted().toArray();
                System.out.printf(Locale.ROOT, "    region %-18s %6d ticks with players  p50 %7.2f  p95 %7.2f ms%n", e.getKey(), ms.length, at(ms, 0.5), at(ms, 0.95));
            });
        }
        Arrays.sort(tps);
        Arrays.sort(p50);
        Arrays.sort(p95);
        final double cpu = Double.parseDouble(s.get("process_cpu_seconds"));
        return new Run(s.get("label"), n, new double[] {100.0 * fast / n, 100.0 * fastTime / Math.max(1, (long) n * buckets), at(tps, 0.5), tps[0], at(p50, 0.5), at(p95, 0.5), p95[n - 1],
            100.0 * late / Math.max(1, all), cpu / seconds, cpu, together.values().stream().mapToInt(java.util.Set::size).average().orElse(0.0),
            mean(players, "EXPLORE", p -> p.distance), mean(players, "EXPLORE", p -> p.behind), players.values().stream().mapToDouble(p -> p.behind).max().orElse(0.0),
            mean(players, "TELEPORT", p -> p.teleports), mean(players, "TELEPORT", p -> p.teleportSeconds), Double.parseDouble(s.get("chunks_loaded_per_second")),
            Double.parseDouble(s.get("chunks_generated_per_second")), ticked[0] / seconds, ticked[1] / seconds, ticked[2] / seconds});
    }

    private static double value(final String[] words, final String name) {
        return Double.parseDouble(words[Arrays.asList(words).indexOf(name) + 1]);
    }

    private static double mean(final Map<Integer, Player> players, final String role, final java.util.function.ToDoubleFunction<Player> of) {
        return players.values().stream().filter(p -> p.role.equals(role)).mapToDouble(of).average().orElse(0.0);
    }

    private static double at(final double[] sorted, final double q) {
        return sorted.length == 0 ? Double.NaN : sorted[Math.min(sorted.length - 1, (int) (sorted.length * q))];
    }
}
