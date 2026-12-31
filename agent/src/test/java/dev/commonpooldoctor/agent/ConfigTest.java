package dev.commonpooldoctor.agent;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigTest {

    private static Config cfg(String args) {
        return Config.load(args, new Properties());
    }

    @Test
    void defaultsMatchDoc03() {
        Config c = cfg(null);
        assertTrue(c.enabled());
        assertEquals("auto", c.mode());
        assertFalse(c.isForceMap());
        assertEquals("commonpool-doctor.jfr", c.jfrFile());
        assertEquals(256L * 1024 * 1024, c.jfrMaxSizeBytes());
        assertEquals(30L * 60 * 1000, c.jfrMaxAgeMillis());
        assertEquals(10L, c.blockThresholdMs());
        assertEquals("common", c.poolScope());
        assertTrue(c.taskEvents());
        assertEquals("sample", c.taskEventMode());
        assertEquals("off", c.propagate());
        assertTrue(c.propagateClearOnEmpty());
        assertArrayEquals(new String[]{"endpoint", "http.route", "uri"}, c.mdcKeys("endpoint"));
    }

    @Test
    void withModeKeepsOtherValues() {
        Config c = cfg("propagate=otel,jfr.file=x.jfr");
        Config map = c.withMode("map");
        assertTrue(map.isForceMap());
        assertEquals("otel", map.propagate());
        assertEquals("x.jfr", map.jfrFile());
        assertEquals("auto", c.mode());
    }

    @Test
    void agentArgsBeatSystemPropertiesBeatDefaults() {
        Properties sys = new Properties();
        sys.setProperty("commonpool.doctor.block.threshold", "25ms");
        sys.setProperty("commonpool.doctor.jfr.file", "sys.jfr");
        sys.setProperty("commonpool.doctor.enabled", "false");
        Config c = Config.load("block.threshold=50ms,jfr.file=arg.jfr", sys);
        assertEquals(50L, c.blockThresholdMs());
        assertEquals("arg.jfr", c.jfrFile());
        assertFalse(c.enabled()); // system property applies when arg is absent
    }

    @Test
    void durationParser() {
        assertEquals(10L, Config.parseDurationMillis("10ms", -1));
        assertEquals(250L, Config.parseDurationMillis("250ms", -1));
        assertEquals(30L * 60 * 1000, Config.parseDurationMillis("30m", -1));
        assertEquals(6L * 3600 * 1000, Config.parseDurationMillis("6h", -1));
        assertEquals(45_000L, Config.parseDurationMillis("45s", -1));
        assertEquals(2L * 86_400_000, Config.parseDurationMillis("2d", -1));
        assertEquals(7L, Config.parseDurationMillis("7", -1));
        assertEquals(99L, Config.parseDurationMillis("lixo", 99L));
        assertEquals(99L, Config.parseDurationMillis(null, 99L));
        assertEquals(99L, Config.parseDurationMillis("", 99L));
        assertEquals(99L, Config.parseDurationMillis("-5ms", 99L));
    }

    @Test
    void sizeParser() {
        assertEquals(256L * 1024 * 1024, Config.parseSizeBytes("256MiB", -1));
        assertEquals(1024L * 1024 * 1024, Config.parseSizeBytes("1GiB", -1));
        assertEquals(512L * 1024, Config.parseSizeBytes("512KiB", -1));
        assertEquals(256_000_000L, Config.parseSizeBytes("256MB", -1));
        assertEquals(1000L, Config.parseSizeBytes("1000", -1));
        assertEquals(7L, Config.parseSizeBytes("ruim", 7L));
    }

    @Test
    void taskMinDurationDefaultsToBlockThreshold() {
        assertEquals(10L, cfg(null).taskMinDurationMs());
        assertEquals(25L, cfg("block.threshold=25ms").taskMinDurationMs());
        assertEquals(0L, cfg("task.minDuration=0ms").taskMinDurationMs());
        assertEquals(3L, cfg("task.minDuration=3ms").taskMinDurationMs());
    }

    @Test
    void taskMinDurationAboveBlockThresholdIsCapped() {
        assertEquals(10L, cfg("task.minDuration=100ms").taskMinDurationMs());
        assertEquals(25L, cfg("block.threshold=25ms,task.minDuration=100ms").taskMinDurationMs());
        assertEquals(5L, cfg("block.threshold=25ms,task.minDuration=5ms").taskMinDurationMs());
    }

    @Test
    void invalidEnumValuesFallBackToDefaults() {
        Config c = cfg("mode=banana,pool.scope=banana,task.eventMode=banana,propagate=banana");
        assertEquals("auto", c.mode());
        assertEquals("common", c.poolScope());
        assertEquals("sample", c.taskEventMode());
        assertEquals("off", c.propagate());
        assertEquals("off", cfg("task.events=false,task.eventMode=all").taskEventMode());
    }

    @Test
    void argsWithCommasInValuesKeepWorking() {
        // mdc.endpoint usa virgula; o separador de args so quebra em "chave=" seguinte.
        Config c = cfg("mdc.endpoint=endpoint,http.route,block.threshold=40ms");
        assertArrayEquals(new String[]{"endpoint", "http.route"}, c.mdcKeys("endpoint"));
        assertEquals(40L, c.blockThresholdMs());
    }
}
