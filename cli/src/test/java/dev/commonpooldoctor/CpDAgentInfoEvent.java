package dev.commonpooldoctor;

import jdk.jfr.Event;
import jdk.jfr.Name;

/** Evento JFR de teste com o nome/fields de dev.commonpooldoctor.agent.CpDAgentInfo. */
@Name("dev.commonpooldoctor.CpDAgentInfo")
public final class CpDAgentInfoEvent extends Event {
    public String version;
    public String mode;
    public String jdk;
    public String propagate;
    public long blockThresholdMs;
    public long taskMinDurationMs;
    public String taskEventMode;
    public String poolScope;
    public int parallelism;
    public int poolSize;
    public boolean starvation;
    public String jfrFile;
    public String jfrMaxSize;
    public String jfrMaxAge;
    public String detectMode;
}
