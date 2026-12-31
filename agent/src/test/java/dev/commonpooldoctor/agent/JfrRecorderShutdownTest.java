package dev.commonpooldoctor.agent;

import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Soak mínimo de shutdown (D-28): com jfr.dumpPeriod > 0 o arquivo final
 * precisa existir, ter mais de 0 bytes e ser legível por RecordingFile.
 * Sem a correção (setDumpOnExit(true)), o hook do JDK podia truncar o destino.
 */
class JfrRecorderShutdownTest {

    private static int countEvents(Path file) throws Exception {
        int n = 0;
        try (RecordingFile rf = new RecordingFile(file)) {
            while (rf.hasMoreEvents()) {
                rf.readEvent();
                n++;
            }
        }
        return n;
    }

    private static Config config(Path file, String dumpPeriod) {
        String arg = "jfr.file=" + file.toString().replace('\\', '/');
        if (dumpPeriod != null) {
            arg += ",jfr.dumpPeriod=" + dumpPeriod;
        }
        return Config.load(arg, new Properties());
    }

    @Test
    void shutdownWithDumpPeriodKeepsReadableRecording(@TempDir Path dir) throws Exception {
        for (int i = 0; i < 10; i++) {
            Path file = dir.resolve("cycle-" + i + ".jfr");
            JfrRecorder recorder = JfrRecorder.start(config(file, "25ms"));
            assertNotNull(recorder, "recorder deve iniciar");
            assertTrue(recorder.isStarted());
            Thread.sleep(60L); // bloqueio real (> threshold 10 ms) garante evento gravado
            recorder.stop();
            assertTrue(Files.isRegularFile(file), "ciclo " + i + ": arquivo ausente");
            assertTrue(Files.size(file) > 0L, "ciclo " + i + ": agent.jfr com 0 bytes");
            assertTrue(countEvents(file) > 0, "ciclo " + i + ": recording sem eventos");
        }
    }

    @Test
    void shutdownWithoutDumpPeriodKeepsReadableRecording(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("no-dump-period.jfr");
        JfrRecorder recorder = JfrRecorder.start(config(file, "0"));
        assertNotNull(recorder, "recorder deve iniciar");
        Thread.sleep(60L);
        recorder.stop();
        assertTrue(Files.isRegularFile(file), "arquivo ausente");
        assertTrue(Files.size(file) > 0L, "agent.jfr com 0 bytes");
        assertTrue(countEvents(file) > 0, "recording sem eventos");
    }
}
