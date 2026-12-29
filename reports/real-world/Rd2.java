import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import java.nio.file.Path;
import java.util.*;
public class Rd2 {
    public static void main(String[] a) throws Exception {
        Map<String,Integer> byType = new TreeMap<>();
        Set<String> threads = new TreeSet<>();
        int tasks = 0;
        try (RecordingFile rf = new RecordingFile(Path.of(a[0]))) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String tn = e.getEventType().getName();
                byType.merge(tn, 1, Integer::sum);
                if (e.getThread() != null) threads.add(e.getThread().getJavaName());
                if (tn.equals("dev.commonpooldoctor.CpDTaskExec")) tasks++;
            }
        }
        System.out.println("tasks=" + tasks);
        byType.forEach((k,v) -> { if (k.startsWith("jdk.") || k.contains("CpD")) System.out.println(k + "=" + v); });
        System.out.println("--- threads (primeiras 25) ---");
        threads.stream().limit(25).forEach(System.out::println);
    }
}