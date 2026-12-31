package dev.commonpooldoctor.agent;

import jdk.jfr.Recording;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Gravação JFR própria do agente (doc 07 §1.5/§1.6): nome
 * {@code commonpool-doctor}, destino {@code jfr.file}, {@code toDisk},
 * {@code maxSize}/{@code maxAge}, os 8 eventos JDK de bloqueio com
 * {@code threshold = block.threshold}. Shutdown hook {@code stop()}+{@code close()}
 * idempotente. Falha -> 1 aviso e o app segue sem gravação.
 */
final class JfrRecorder {
    private static final String[] BLOCK_EVENTS = {
            "jdk.ThreadPark",
            "jdk.JavaMonitorEnter",
            "jdk.JavaMonitorWait",
            "jdk.ThreadSleep",
            "jdk.SocketRead",
            "jdk.SocketWrite",
            "jdk.FileRead",
            "jdk.FileWrite",
    };

    private final Config cfg;
    private final Recording recording;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private volatile boolean started;

    private JfrRecorder(Config cfg, Recording recording) {
        this.cfg = cfg;
        this.recording = recording;
    }

    boolean isStarted() {
        return started;
    }

    static JfrRecorder start(Config cfg) {
        Recording recording = null;
        try {
            recording = new Recording();
            recording.setName("commonpool-doctor");
            Path dest = Paths.get(cfg.jfrFile());
            recording.setDestination(dest);
            recording.setToDisk(true);
            long maxSize = cfg.jfrMaxSizeBytes();
            long maxAgeMs = cfg.jfrMaxAgeMillis();
            recording.setMaxSize(maxSize > 0 ? maxSize : 256L * 1024 * 1024);
            recording.setMaxAge(Duration.ofMillis(maxAgeMs > 0 ? maxAgeMs : 30L * 60 * 1000));
            // B2: dump periodico para o arquivo nunca ficar 0 bytes com o processo vivo
            // (morte abrupta preserva o ultimo dump legivel). A API nao tem dump
            // periodico: thread daemon chama dump(tmp) + rename atomico a cada periodo.
            long dumpPeriodMs = cfg.jfrDumpPeriodMillis();
            // Nao habilitar setDumpOnExit: o hook proprio (stop + close) ja grava o
            // destino na saida normal, e o dump periodico cobre morte abrupta.
            // Com dump-on-exit ligado, o hook do JDK disputa com o nosso e pode
            // reabrir o destino depois do close, falhando com "Missing chunkfile"
            // e deixando o arquivo final com 0 bytes.
            String thresholdMs = String.valueOf(cfg.blockThresholdMs());
            for (String eventName : BLOCK_EVENTS) {
                try {
                    recording.enable(eventName).withThreshold(Duration.ofMillis(cfg.blockThresholdMs())).withStackTrace();
                } catch (Throwable ignored) {
                    // evento ausente nesta JDK: o CLI reaplica o threshold no join
                }
            }
            recording.enable(CpDTaskStart.class);
            recording.enable(CpDTaskExec.class);
            recording.enable(CpDStarvation.class);
            recording.enable(CpDAgentInfo.class);
            recording.start();
            JfrRecorder recorder = new JfrRecorder(cfg, recording);
            recorder.started = true;
            if (dumpPeriodMs > 0L) {
                recorder.startDumpThread(dumpPeriodMs);
            }
            Thread hook = new Thread(recorder::stop, "commonpool-doctor-jfr-shutdown");
            hook.setDaemon(true);
            try {
                Runtime.getRuntime().addShutdownHook(hook);
            } catch (Throwable ignored) {
                // JVM já encerrando: sem hook, o arquivo fica como o JFR deixar
            }
            return recorder;
        } catch (Throwable t) {
            try {
                if (recording != null) {
                    recording.close();
                }
            } catch (Throwable ignored) {
                // nada a fazer
            }
            System.err.println("[commonpool-doctor] JFR unavailable; app continues without recording: " + t);
            System.err.flush();
            return null;
        }
    }

    private volatile Thread dumpThread;

    /** Thread daemon de dump periódico (B2): dump(tmp) + rename atômico sobre o destino. */
    void startDumpThread(long periodMs) {
        try {
            Thread t = new Thread(() -> dumpLoop(periodMs), "commonpool-doctor-dump");
            t.setDaemon(true);
            dumpThread = t;
            t.start();
        } catch (Throwable ignored) {
            // sem dump periódico: segue como antes
        }
    }

    private void dumpLoop(long periodMs) {
        try {
            while (!stopped.get()) {
                try {
                    Thread.sleep(Math.max(1L, periodMs));
                } catch (InterruptedException e) {
                    break;
                }
                if (stopped.get()) {
                    break;
                }
                try {
                    Path dest = Paths.get(cfg.jfrFile());
                    Path tmp = dest.resolveSibling(dest.getFileName() + ".tmp");
                    recording.dump(tmp);
                    try {
                        java.nio.file.Files.move(tmp, dest,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (Throwable moveFailed) {
                        try {
                            java.nio.file.Files.move(tmp, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        } catch (Throwable ignored) {
                            // destino ocupado (dump do stop em andamento): proxima volta tenta de novo
                        }
                    }
                } catch (Throwable ignored) {
                    // dump periódico nunca derruba o app
                }
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    /** Idempotente e thread-safe: stop + close uma única vez. */
    void stop() {
        try {
            if (!stopped.compareAndSet(false, true)) {
                return;
            }
            try {
                recording.stop();
            } catch (Throwable ignored) {
                // já parado
            }
            try {
                Thread dt = dumpThread;
                if (dt != null) {
                    dt.interrupt();
                }
            } catch (Throwable ignored) {
                // nunca propaga
            }
            try {
                recording.close();
            } catch (Throwable ignored) {
                // já fechado
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    Config config() {
        return cfg;
    }
}
