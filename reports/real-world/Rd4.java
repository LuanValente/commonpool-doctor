import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import java.nio.file.Path;
import java.util.*;
public class Rd4 {
    record T(String thread, long startMs, long endMs) {}
    public static void main(String[] a) throws Exception {
        List<T> tasks = new ArrayList<>();
        Map<String,Integer> verdict = new TreeMap<>();
        long maxOverrunMs = 0;
        try (RecordingFile rf = new RecordingFile(Path.of(a[0]))) {
            List<RecordedEvent> sleeps = new ArrayList<>();
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String tn = e.getEventType().getName();
                if (tn.equals("dev.commonpooldoctor.CpDTaskExec")) {
                    long s; long d;
                    try { s = e.getLong("startEpochMillis"); d = e.getLong("durationNanos"); } catch (Throwable t) { continue; }
                    tasks.add(new T(jt(e), s, s + d / 1_000_000L));
                } else if (tn.equals("jdk.ThreadSleep")) {
                    sleeps.add(e);
                }
            }
            for (RecordedEvent e : sleeps) {
                String j = jt(e);
                if (j == null || !j.startsWith("ForkJoinPool")) continue;
                long bs = e.getStartTime().toEpochMilli();
                long be = bs + e.getDuration().toMillis();
                boolean startInside = false, fullInside = false;
                long bestOverrun = Long.MAX_VALUE;
                for (T t : tasks) {
                    if (!j.equals(t.thread)) continue;
                    if (bs >= t.startMs - 5 && bs <= t.endMs + 5) startInside = true;
                    if (bs >= t.startMs - 5 && be <= t.endMs + 5) fullInside = true;
                    if (bs >= t.startMs - 5) bestOverrun = Math.min(bestOverrun, be - t.endMs);
                }
                if (fullInside) verdict.merge("fullInside", 1, Integer::sum);
                else if (startInside) verdict.merge("startInsideOnly", 1, Integer::sum);
                else verdict.merge("outside", 1, Integer::sum);
                if (bestOverrun != Long.MAX_VALUE) maxOverrunMs = Math.max(maxOverrunMs, bestOverrun);
            }
        }
        System.out.println("tasks=" + tasks.size());
        verdict.forEach((k,v) -> System.out.println(k + "=" + v));
        System.out.println("maxOverrunMs=" + maxOverrunMs);
    }
    static String jt(RecordedEvent e) { try { return e.getThread() == null ? null : e.getThread().getJavaName(); } catch (Throwable t) { return null; } }
}