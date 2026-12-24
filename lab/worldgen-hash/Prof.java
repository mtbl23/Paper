import java.nio.file.Path;
import java.util.*;
import jdk.jfr.consumer.*;

/** Lab only. usage: java Prof.java file.jfr <thread name prefix> [inclusive filter] : self and inclusive shares of CPU samples. */
public class Prof {
    public static void main(final String[] args) throws Exception {
        final Map<String, Integer> self = new HashMap<>(), incl = new HashMap<>(), callers = new HashMap<>();
        final Map<String, Long> alloc = new HashMap<>();
        int total = 0;
        long allocTotal = 0;
        final String filter = args.length > 2 ? args[2] : null;
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                final RecordedEvent event = file.readEvent();
                final String type = event.getEventType().getName();
                final boolean sample = type.equals("jdk.ExecutionSample") || type.equals("jdk.CPUTimeSample");
                final boolean allocation = type.equals("jdk.ObjectAllocationSample");
                if ((!sample && !allocation) || event.getStackTrace() == null) continue;
                final RecordedThread thread = sample && event.hasField("sampledThread") ? event.getThread("sampledThread") : event.getThread();
                if (thread == null || thread.getJavaName() == null || !thread.getJavaName().startsWith(args[1])) continue;
                final List<RecordedFrame> frames = event.getStackTrace().getFrames();
                if (filter != null && frames.stream().noneMatch(f -> name(f).contains(filter))) continue;
                if (allocation) {
                    final long weight = event.getLong("weight");
                    allocTotal += weight;
                    final StringBuilder key = new StringBuilder(event.getClass("objectClass").getName());
                    for (int i = 0; i < Math.min(4, frames.size()); ++i) key.append(" < ").append(name(frames.get(i)));
                    alloc.merge(key.toString(), weight, Long::sum);
                    continue;
                }
                ++total;
                self.merge(name(frames.get(0)), 1, Integer::sum);
                final StringBuilder key = new StringBuilder();
                for (int i = 0; i < Math.min(4, frames.size()); ++i) key.append(i == 0 ? "" : " < ").append(name(frames.get(i)));
                callers.merge(key.toString(), 1, Integer::sum);
                final Set<String> seen = new HashSet<>();
                for (final RecordedFrame frame : frames) if (seen.add(name(frame))) incl.merge(name(frame), 1, Integer::sum);
            }
        }
        System.out.println("samples " + total);
        print("SELF", self, total, 45);
        print("INCLUSIVE", incl, total, 110);
        print("STACK TOP", callers, total, 40);
        System.out.println("== ALLOCATION");
        final long all = allocTotal;
        alloc.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(40)
            .forEach(e -> System.out.printf("%5.1f%% %s%n", 100.0 * e.getValue() / all, e.getKey()));
    }

    static void print(final String title, final Map<String, Integer> map, final int total, final int limit) {
        System.out.println("== " + title);
        map.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(limit)
            .forEach(e -> System.out.printf("%5.1f%% %s%n", 100.0 * e.getValue() / total, e.getKey()));
    }

    static String name(final RecordedFrame frame) {
        final String type = frame.getMethod().getType().getName();
        return type.substring(type.lastIndexOf('.') + 1) + "." + frame.getMethod().getName();
    }
}
