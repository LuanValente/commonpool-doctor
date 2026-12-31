package dev.commonpooldoctor.cli;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Sonda temporaria do gate: falha de proposito. */
class GateProbeTest {
    @Test
    void deliberateFailure() {
        assertTrue(false, "falha deliberada do teste do gate");
    }
}
