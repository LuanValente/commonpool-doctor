package dev.commonpooldoctor.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Configuração do agente. Precedência:
 * argumentos do agente (-javaagent:...=chave=valor,chave=valor)
 * > system properties commonpool.doctor.* > defaults.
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
        return new Config(merged);
    }

    String get(String key, String def) {
        String v = values.get(key);
        return (v != null) ? v : def;
    }

    boolean enabled() {
        return Boolean.parseBoolean(get("enabled", "true"));
    }

    boolean isForceMap() {
        return "map".equalsIgnoreCase(get("mode", "auto"));
    }

    boolean verbose() {
        return Boolean.parseBoolean(get("verbose", "false"));
    }

    String propagate() {
        return get("propagate", "off");
    }

    String bootstrapJar() {
        String v = get("bootstrapJar", null);
        return (v == null || v.isBlank()) ? null : v;
    }

    /** M0/teste de schema: diretório onde o bytecode transformado é gravado. */
    String dumpDir() {
        String v = get("dump.dir", null);
        return (v == null || v.isBlank()) ? null : v;
    }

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
        String raw = get("mdc." + field, def);
        List<String> keys = new ArrayList<>();
        for (String part : raw.split(",")) {
            String k = part.trim();
            if (!k.isEmpty()) {
                keys.add(k);
            }
        }
        return keys.toArray(new String[0]);
    }
}
