package dev.commonpooldoctor.cli;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MainTest {
    @Test
    void versionPrintsAndExitsZero() throws Exception {
        // versao esperada vem do project.version filtrado pelo Maven, nunca de uma string fixa
        Properties props = new Properties();
        try (InputStream in = MainTest.class.getResourceAsStream("/dev/commonpooldoctor/cli/cli-version.properties")) {
            assertNotNull(in, "cli-version.properties filtrado ausente");
            props.load(in);
        }
        String expected = props.getProperty("version");
        assertNotNull(expected);
        assertEquals(expected, Main.version());
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        int code = Main.run(new String[] {"version"}, out, err);
        assertEquals(0, code);
        assertEquals("commonpool-doctor " + expected + "\n", out.toString());
        assertTrue(out.toString().contains("commonpool-doctor"));
    }

    @Test
    void missingFileExits2() throws Exception {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"),
                "cpd-missing-" + System.nanoTime() + ".jfr");
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        int code = Main.run(new String[] {"report", missing.toString()}, out, err);
        assertEquals(2, code);
        assertTrue(err.toString().contains("nao encontrado"));
    }

    @Test
    void notJfrExits3() throws Exception {
        Path fake = Files.createTempFile("cpd-fake-", ".jfr");
        try {
            Files.writeString(fake, "ola");
            StringBuilder out = new StringBuilder();
            StringBuilder err = new StringBuilder();
            int code = Main.run(new String[] {"report", fake.toString()}, out, err);
            assertEquals(3, code);
        } finally {
            try { Files.deleteIfExists(fake); } catch (Exception ignored) { fake.toFile().deleteOnExit(); }
        }
    }
}
