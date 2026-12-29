package org.slf4j;

import java.util.HashMap;
import java.util.Map;

/**
 * Stub mínimo de org.slf4j.MDC apenas para a demo do M0 simular o MDC do
 * request sem adicionar dependência SLF4J ao agente. Tem a mesma assinatura
 * de leitura usada pela captura de borda (get(String)).
 */
public final class MDC {
    private static final ThreadLocal<Map<String, String>> CTX = new ThreadLocal<>();

    private MDC() {
    }

    public static void put(String key, String value) {
        Map<String, String> map = CTX.get();
        if (map == null) {
            map = new HashMap<>();
            CTX.set(map);
        }
        map.put(key, value);
    }

    public static String get(String key) {
        Map<String, String> map = CTX.get();
        return (map == null) ? null : map.get(key);
    }

    public static void remove(String key) {
        Map<String, String> map = CTX.get();
        if (map != null) {
            map.remove(key);
        }
    }

    public static void clear() {
        CTX.remove();
    }
}
