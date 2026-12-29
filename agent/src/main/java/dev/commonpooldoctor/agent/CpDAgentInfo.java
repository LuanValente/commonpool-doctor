package dev.commonpooldoctor.agent;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Configuração e modo efetivo do agente (schema v1 — doc 07 §1.3 + D-8).
 *
 * <p>Emitido 1× no start e 1× no shutdown. {@code parallelism} e {@code poolSize}
 * do commonPool já nascem no M1 (decisão D-8 em {@code DECISOES.md}).</p>
 */
@Name("dev.commonpooldoctor.CpDAgentInfo")
@Category("commonpooldoctor")
@Description("Configuração do agente commonpool-doctor")
@StackTrace(false)
final class CpDAgentInfo extends Event {
    @Description("Versão do agente")
    String version;

    @Description("FIELD | MAP | MAP-DEGRADED | NONE")
    String mode;

    @Description("java.version + java.vm.version")
    String jdk;

    @Description("off | mdc | otel | all")
    String propagate;

    @Description("block.threshold (ms)")
    long blockThresholdMs;

    @Description("task.minDuration (ms)")
    long taskMinDurationMs;

    @Description("sample | all | off")
    String taskEventMode;

    @Description("common | all")
    String poolScope;

    @Description("parallelism do commonPool")
    int parallelism;

    @Description("poolSize do commonPool")
    int poolSize;

    @Description("Sampler de starvation ligado (M2)")
    boolean starvation;

    @Description("Arquivo da gravação JFR")
    String jfrFile;

    @Description("jfr.maxSize como configurado")
    String jfrMaxSize;

    @Description("jfr.maxAge como configurado")
    String jfrMaxAge;

    @Description("jfr no M1; hook reservado (M3)")
    String detectMode;
}
