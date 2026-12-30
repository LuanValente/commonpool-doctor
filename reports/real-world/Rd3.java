import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import java.nio.file.Path;
public class Rd3 {
    public static void main(String[] a) throws Exception {
        int shownT = 0, shownB = 0;
        try (RecordingFile rf = new RecordingFile(Path.of(a[0]))) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String tn = e.getEventType().getName();
                if (tn.equals("dev.commonpooldoctor.CpDTaskExec") && shownT < 3) {
                    shownT++;
                    System.out.println("TASK threadField=" + str(e,"threadName") + " jfrThread=" + jthread(e)
                        + " startMs=" + lng(e,"startEpochMillis") + " durNs=" + lng(e,"durationNanos")
                        + " startJfrMs=" + e.getStartTime().toEpochMilli() + " req=" + str(e,"requestId"));
                } else if (tn.equals("jdk.ThreadSleep") && shownB < 3) {
                    String j = jthread(e);
                    if (j != null && j.startsWith("ForkJoinPool")) {
                        shownB++;
                        System.out.println("SLEEP jfrThread=" + j + " startJfrMs=" + e.getStartTime().toEpochMilli()
                            + " durMs=" + e.getDuration().toMillis());
                    }
                }
            }
        }
        System.out.println("shownT=" + shownT + " shownB=" + shownB);
    }
    static String jthread(RecordedEvent e) {
        try { return e.getThread() == null ? null : e.getThread().getJavaName(); } catch (Throwable t) { return "?"; }
    }
    static String str(RecordedEvent e, String f) { try { return e.getString(f); } catch (Throwable t) { return "ERR:" + t; } }
    static long lng(RecordedEvent e, String f) { try { return e.getLong(f); } catch (Throwable t) { return -1L; } }
}