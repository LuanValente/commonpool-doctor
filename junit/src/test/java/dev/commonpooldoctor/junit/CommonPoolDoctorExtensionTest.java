package dev.commonpooldoctor.junit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Prova do aceite M2: o teste aninhado que bloqueia o commonPool falha com
 * {@link BlockingInCommonPoolError} e mensagem útil (US-4); o teste saudável
 * passa. As fixtures rodam via launcher para observar a falha sem derrubar
 * esta suíte.
 */
final class CommonPoolDoctorExtensionTest {

    @ExtendWith(CommonPoolDoctorExtension.class)
    static final class BlockingFixture {
        @Test
        @FailOnCommonPoolBlocking(minBlockedMs = 10L)
        void sleepsInsideParallelStream() throws Exception {
            IntStream.range(0, 4).parallel().forEach(i -> {
                try {
                    Thread.sleep(120L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    @ExtendWith(CommonPoolDoctorExtension.class)
    static final class HealthyFixture {
        @Test
        @FailOnCommonPoolBlocking(minBlockedMs = 10L)
        void cpuOnlyParallelStreamPasses() {
            long sum = IntStream.range(0, 10_000).parallel().mapToLong(i -> i * 2L).sum();
            assertTrue(sum > 0);
        }
    }

    @Test
    void healthyFixturePasses() {
        TestExecutionSummary summary = runFixture(HealthyFixture.class);
        assertEquals(0, summary.getTestsFailedCount(), () -> String.valueOf(summary.getFailures()));
        assertEquals(1, summary.getTestsSucceededCount());
    }

    @Test
    void blockingFixtureFailsWithUsefulMessage() {
        TestExecutionSummary summary = runFixture(BlockingFixture.class);
        assertEquals(1, summary.getTestsFailedCount());
        String failure = summary.getFailures().stream()
                .map(f -> String.valueOf(f.getException()))
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(failure.contains("BlockingInCommonPoolError"), failure);
        assertTrue(failure.contains("ForkJoinPool.commonPool-worker"), failure);
        assertTrue(failure.matches("(?s).*bloqueou\\s+\\d+\\s*ms.*"), failure);
    }

    private static TestExecutionSummary runFixture(Class<?> fixture) {
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(fixture))
                .build();
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        return listener.getSummary();
    }
}