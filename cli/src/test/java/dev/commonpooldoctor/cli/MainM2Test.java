package dev.commonpooldoctor.cli;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MainM2Test {
    private Path demoDump() {
        Path p = Path.of("..", "reports", "m1", "jdk21-temurin", "app.jfr");
        return Files.isRegularFile(p) ? p : Path.of("reports", "m1", "jdk21-temurin", "app.jfr");
    }

    @Test
    void jsonSchemaV1Shape() throws Exception {
        Path jfr = demoDump();
        if (!Files.isRegularFile(jfr)) return;
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        int code = Main.run(new String[] {"report", jfr.toString(), "--format", "json", "--requests"}, out, err);
        assertEquals(0, code);
        String json = out.toString();
        assertTrue(json.contains("\"schemaVersion\": \"1\""));
        assertTrue(json.contains("\"blockedMsPerRequestP95\":"));
        assertTrue(json.contains("\"episodes\": []"));
        assertTrue(json.contains("GET /sleep"));
    }

    @Test
    void gateFailsAndPasses() throws Exception {
        Path jfr = demoDump();
        if (!Files.isRegularFile(jfr)) return;
        StringBuilder out1 = new StringBuilder();
        int c1 = Main.run(new String[] {"gate", jfr.toString(), "--fail-over", "blockedEvents=0"}, out1, new StringBuilder());
        assertEquals(1, c1);
        assertTrue(out1.toString().contains("FAIL"));
        StringBuilder out2 = new StringBuilder();
        int c2 = Main.run(new String[] {"gate", jfr.toString(), "--fail-over", "blockedMsPerRequestP95>100000"}, out2, new StringBuilder());
        assertEquals(0, c2);
        assertTrue(out2.toString().contains("PASS"));
    }

    @Test
    void gateUnknownMetricExits2() throws Exception {
        Path jfr = demoDump();
        if (!Files.isRegularFile(jfr)) return;
        int code = Main.run(new String[] {"gate", jfr.toString(), "--fail-over", "nope>1"}, new StringBuilder(), new StringBuilder());
        assertEquals(2, code);
    }

    @Test
    void mergeProducesReadableDump() throws Exception {
        Path jfr = demoDump();
        if (!Files.isRegularFile(jfr)) return;
        Path merged = Files.createTempFile("cpd-merged-", ".jfr");
        try {
            int code = Main.run(new String[] {"merge", jfr.toString(), jfr.toString(), "-o", merged.toString()}, new StringBuilder(), new StringBuilder());
            assertEquals(0, code);
            assertTrue(Files.size(merged) > 0);
            StringBuilder out = new StringBuilder();
            int rc = Main.run(new String[] {"report", merged.toString()}, out, new StringBuilder());
            assertEquals(0, rc);
            assertTrue(out.toString().contains("GET /sleep"));
        } finally {
            try { Files.deleteIfExists(merged); } catch (Exception ignored) { merged.toFile().deleteOnExit(); }
        }
    }

    @Test
    void rulesParsingStrict() {
        List<Report.GateRule> rules = Report.parseGateRules(List.of("blockedEvents=0", "blockedMsPerRequestP95>50"));
        assertEquals(2, rules.size());
        assertEquals("blockedEvents", rules.get(0).metric);
        assertEquals(0L, rules.get(0).limit);
        try {
            Report.parseGateRules(List.of("blockedEvents"));
            throw new AssertionError("esperava IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("regra invalida"));
        }
    }
}