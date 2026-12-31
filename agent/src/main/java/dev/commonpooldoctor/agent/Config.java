package dev.commonpooldoctor.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Configuração do agente. Precedência:
 * argumentos do agente (-javaagent:...=chave=valor,chave=valor)
 * > system properties commonpool.doctor.* > defaults.
 *
 * <p>Superfície pública congelada no M1 — ver doc 03 §6. Todos os getters são
 * tolerantes: valor inválido/ausente cai para o default, nunca lança.</p>
 */
final class Config {
    private static final String PREFIX = "commonpool.doctor.";
    private static final Pattern ARG_SEPARATOR = Pattern.compile(",(?=[A-Za-z][A-Za-z0-9_.]*=)");

    private final Map<String, String> values;

    private Config(Map<String, String> values) {
        this.values = values;
    }

    static Config load(String agentArgs, Properties systemProperties) {
        Map<String, String> merged = new HashMap<>();
        if (systemProperties != null) {
            for (String name : systemProperties.stringPropertyNames()) {
                if (name.startsWith(PREFIX)) {
                    merged.put(name.substring(PREFIX.length()), systemProperties.getProperty(name));
                }
            }
        }
        if (agentArgs != null && !agentArgs.isBlank()) {
            for (String entry : ARG_SEPARATOR.split(agentArgs.trim())) {
                int eq = entry.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = entry.substring(0, eq).trim();
                String value = entry.substring(eq + 1).trim();
                if (!key.isEmpty()) {
                    merged.put(key, value);
                }
            }
        }
        Config config = new Config(merged);
        config.warnInvalidEnums();
        config.warnTaskMinDuration();
        return config;
    }

    /** task.minDuration acima de block.threshold quebraria a atribuicao no modo sample. */
    private void warnTaskMinDuration() {
        try {
            String raw = get("task.minDuration", null);
            if (raw == null || raw.isBlank()) {
                return;
            }
            long parsed = parseDurationMillis(raw, blockThresholdMs());
            if (parsed > blockThresholdMs()) {
                System.err.println("[commonpool-doctor] task.minDuration=" + parsed
                        + "ms maior que block.threshold=" + blockThresholdMs()
                        + "ms; usando block.threshold para nao perder tarefas com bloqueio reportavel");
                System.err.flush();
            }
        } catch (Throwable ignored) {
            // aviso nunca quebra o load
        }
    }

    /** B3: valor invalido de enum nao degrada em silencio — 1 aviso no stderr. */
    void warnInvalidEnums() {
        try {
            StringBuilder sb = new StringBuilder();
            String mode = get("mode", null);
            if (mode != null && !isOneOf(mode, "auto", "field", "map")) {
                sb.append(" mode=").append(mode);
            }
            String prop = get("propagate", null);
            if (prop != null && !isOneOf(prop, "off", "mdc", "otel", "all")) {
                sb.append(" propagate=").append(prop);
            }
            String scope = get("pool.scope", null);
            if (scope != null && !isOneOf(scope, "common", "all")) {
                sb.append(" pool.scope=").append(scope);
            }
            String tem = get("task.eventMode", null);
            if (tem != null && !isOneOf(tem, "sample", "all", "off")) {
                sb.append(" task.eventMode=").append(tem);
            }
            if (sb.length() > 0) {
                System.err.println("[commonpool-doctor] configuracao invalida ignorada (usando default):" + sb);
                System.err.flush();
            }
        } catch (Throwable ignored) {
            // aviso nunca quebra o load
        }
    }

    private static boolean isOneOf(String raw, String... allowed) {
        String v = raw.trim().toLowerCase(Locale.ROOT);
        for (String a : allowed) {
            if (a.equals(v)) {
                return true;
            }
        }
        return false;
    }

    String get(String key, String def) {
        String v = values.get(key);
        return (v != null) ? v : def;
    }

    boolean enabled() {
        return Boolean.parseBoolean(get("enabled", "true"));
    }

    /** modo de operação: auto | field | map (default auto). */
    String mode() {
        String m = get("mode", "auto").trim().toLowerCase(Locale.ROOT);
        return ("field".equals(m) || "map".equals(m) || "auto".equals(m)) ? m : "auto";
    }

    boolean isForceMap() {
        return "map".equals(mode());
    }

    boolean isForceField() {
        return "field".equals(mode());
    }

    /** Cópia com mode sobrescrito (usado para auto-MAP quando há outro javaagent). */
    Config withMode(String newMode) {
        Map<String, String> copy = new HashMap<>(values);
        copy.put("mode", newMode);
        return new Config(copy);
    }

    boolean verbose() {
        return Boolean.parseBoolean(get("verbose", "false"));
    }

    /** off | mdc | otel | all (default off). No M1 o attacher fica null mesmo se configurado. */
    String propagate() {
        String p = get("propagate", "off").trim().toLowerCase(Locale.ROOT);
        return ("mdc".equals(p) || "otel".equals(p) || "all".equals(p)) ? p : "off";
    }

    boolean propagateClearOnEmpty() {
        return Boolean.parseBoolean(get("propagate.clearOnEmpty", "true"));
    }

    String bootstrapJar() {
        String v = get("bootstrapJar", null);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    /** M0/teste de schema: diretório onde o bytecode transformado é gravado. */
    String dumpDir() {
        String v = get("dump.dir", null);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    // ---- JFR (doc 03 §6 / doc 07 §1.6) ----

    String jfrFile() {
        String v = get("jfr.file", "commonpool-doctor.jfr");
        return (v == null || v.isBlank()) ? "commonpool-doctor.jfr" : v.trim();
    }

    String jfrMaxSizeRaw() {
        String v = get("jfr.maxSize", "256MiB");
        return (v == null || v.isBlank()) ? "256MiB" : v.trim();
    }

    long jfrMaxSizeBytes() {
        return parseSizeBytes(jfrMaxSizeRaw(), 256L * 1024 * 1024);
    }

    String jfrMaxAgeRaw() {
        String v = get("jfr.maxAge", "30m");
        return (v == null || v.isBlank()) ? "30m" : v.trim();
    }

    long jfrMaxAgeMillis() {
        return parseDurationMillis(jfrMaxAgeRaw(), 30L * 60 * 1000);
    }

    /** Periodo de dump parcial (default 1m; 0/off desliga). B2 do teste de campo. */
    long jfrDumpPeriodMillis() {
        String v = get("jfr.dumpPeriod", "1m");
        if (v == null || v.isBlank() || "off".equalsIgnoreCase(v.trim()) || "0".equals(v.trim())) {
            return 0L;
        }
        long parsed = parseDurationMillis(v, 60_000L);
        return parsed > 0 ? parsed : 60_000L;
    }

    // ---- threshold / pool / tarefas ----

    long blockThresholdMs() {
        return parseDurationMillis(get("block.threshold", "10ms"), 10L);
    }

    String poolScope() {
        String s = get("pool.scope", "common").trim().toLowerCase(Locale.ROOT);
        return "all".equals(s) ? "all" : "common";
    }

    boolean taskEvents() {
        return Boolean.parseBoolean(get("task.events", "true"));
    }

    /** sample | all | off (default sample). */
    String taskEventMode() {
        if (!taskEvents()) {
            return "off";
        }
        String m = get("task.eventMode", "sample").trim().toLowerCase(Locale.ROOT);
        return ("all".equals(m) || "off".equals(m)) ? m : "sample";
    }

    /**
     * Duração mínima de uma tarefa para emitir CpDTaskExec em mode=sample.
     * Default (chave ausente) = block.threshold; um "0ms" explícito vale 0.
     */
    long taskMinDurationMs() {
        String v = get("task.minDuration", null);
        if (v == null || v.isBlank()) {
            return blockThresholdMs();
        }
        long parsed = parseDurationMillis(v, blockThresholdMs());
        return Math.min(parsed, blockThresholdMs());
    }

    /** Limite de entradas do mapa MAP; acima disso o agente para de publicar (MAP-DEGRADED). */
    long mapMaxEntries() {
        String v = get("map.maxEntries", null);
        if (v == null) {
            v = get("cpd.map.maxEntries", "1000000");
        }
        try {
            long n = Long.parseLong(v.trim());
            return n > 0 ? n : 1_000_000L;
        } catch (Throwable t) {
            return 1_000_000L;
        }
    }

    boolean starvationEnabled() {
        // Sampler é M2: a chave é reconhecida já no M1 (CpDAgentInfo.starvation=false),
        // mas nenhum sampler é iniciado nesta versão.
        return Boolean.parseBoolean(get("starvation.enabled", "true"));
    }

    long starvationIntervalMs() {
        long v = parseDurationMillis(get("starvation.interval", "250ms"), 250L);
        return v >= 10L ? v : 250L;
    }

    /** Duração mínima do episódio para virar evento (default: 2 x intervalo). */
    long starvationMinDurationMs() {
        String v = get("starvation.minDuration", null);
        if (v == null || v.isBlank()) {
            return 2L * starvationIntervalMs();
        }
        long parsed = parseDurationMillis(v, 2L * starvationIntervalMs());
        return parsed > 0 ? parsed : 2L * starvationIntervalMs();
    }

    /** Reemissão parcial de episódio longo (default 30s). */
    long starvationMaxEventIntervalMs() {
        long v = parseDurationMillis(get("starvation.maxEventInterval", "30s"), 30_000L);
        return v > 0 ? v : 30_000L;
    }

    // ---- OTel (reconhecido, não usado no M1) ----

    String otelEnabled() {
        String v = get("otel.enabled", "auto");
        return (v == null || v.isBlank()) ? "auto" : v.trim().toLowerCase(Locale.ROOT);
    }

    String[] otelEndpointAttributes() {
        return splitCsv(get("otel.endpointAttributes", "http.route,url.path,http.target"));
    }

    // ---- MDC ----

    String[] mdcKeys(String field) {
        String def;
        switch (field) {
            case "requestId":
                def = "requestId";
                break;
            case "traceId":
                def = "traceId";
                break;
            case "spanId":
                def = "spanId";
                break;
            case "endpoint":
                def = "endpoint,http.route,uri";
                break;
            default:
                def = field;
        }
        return splitCsv(get("mdc." + field, def));
    }

    private static String[] splitCsv(String raw) {
        List<String> keys = new ArrayList<>();
        if (raw != null) {
            for (String part : raw.split(",")) {
                String k = part.trim();
                if (!k.isEmpty()) {
                    keys.add(k);
                }
            }
        }
        return keys.toArray(new String[0]);
    }

    // ---- parsers (nunca lançam) ----

    /** Aceita 10ms, 250ms, 30m, 6h, 45s, 2d e número puro (= ms). Inválido -> default. */
    static long parseDurationMillis(String raw, long defMs) {
        if (raw == null) {
            return defMs;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT).replace(" ", "");
        if (s.isEmpty()) {
            return defMs;
        }
        try {
            long mult;
            String num;
            if (s.endsWith("ms")) {
                mult = 1L;
                num = s.substring(0, s.length() - 2);
            } else if (s.endsWith("s")) {
                mult = 1_000L;
                num = s.substring(0, s.length() - 1);
            } else if (s.endsWith("m")) {
                mult = 60_000L;
                num = s.substring(0, s.length() - 1);
            } else if (s.endsWith("h")) {
                mult = 3_600_000L;
                num = s.substring(0, s.length() - 1);
            } else if (s.endsWith("d")) {
                mult = 86_400_000L;
                num = s.substring(0, s.length() - 1);
            } else {
                mult = 1L;
                num = s;
            }
            long v = Long.parseLong(num);
            return v < 0 ? defMs : v * mult;
        } catch (Throwable t) {
            return defMs;
        }
    }

    /** Aceita 256MiB, 256MB, 1GiB, 512KiB, 1000 e o sufixo simples K/M/G. Inválido -> default. */
    static long parseSizeBytes(String raw, long defBytes) {
        if (raw == null) {
            return defBytes;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT).replace(" ", "");
        if (s.isEmpty()) {
            return defBytes;
        }
        try {
            long mult;
            String num;
            if (s.endsWith("mib")) {
                mult = 1024L * 1024;
                num = s.substring(0, s.length() - 3);
            } else if (s.endsWith("gib")) {
                mult = 1024L * 1024 * 1024;
                num = s.substring(0, s.length() - 3);
            } else if (s.endsWith("kib")) {
                mult = 1024L;
                num = s.substring(0, s.length() - 3);
            } else if (s.endsWith("mb")) {
                mult = 1_000_000L;
                num = s.substring(0, s.length() - 2);
            } else if (s.endsWith("gb")) {
                mult = 1_000_000_000L;
                num = s.substring(0, s.length() - 2);
            } else if (s.endsWith("kb")) {
                mult = 1_000L;
                num = s.substring(0, s.length() - 2);
            } else if (s.endsWith("m")) {
                mult = 1024L * 1024;
                num = s.substring(0, s.length() - 1);
            } else if (s.endsWith("g")) {
                mult = 1024L * 1024 * 1024;
                num = s.substring(0, s.length() - 1);
            } else if (s.endsWith("k")) {
                mult = 1024L;
                num = s.substring(0, s.length() - 1);
            } else if (s.endsWith("b")) {
                mult = 1L;
                num = s.substring(0, s.length() - 1);
            } else {
                mult = 1L;
                num = s;
            }
            long v = Long.parseLong(num);
            return v < 0 ? defBytes : v * mult;
        } catch (Throwable t) {
            return defBytes;
        }
    }
}
