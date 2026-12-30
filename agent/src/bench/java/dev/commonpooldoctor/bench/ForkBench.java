package dev.commonpooldoctor.bench;

import org.openjdk.jmh.annotations.*;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveTask;
import java.util.stream.LongStream;

/**
 * Micro-benchmarks do overhead do agente (WP5): fork de filho/raiz,
 * doExec trivial e stream CPU-bound, com e sem o agente via -javaagent
 * no comando da JVM do fork do JMH.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(java.util.concurrent.TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class ForkBench {
    private ForkJoinPool pool;

    @Setup(Level.Trial)
    public void setup() {
        pool = ForkJoinPool.commonPool();
    }

    static final class TrivialTask extends RecursiveTask<Long> {
        private final long value;

        TrivialTask(long value) {
            this.value = value;
        }

        @Override
        protected Long compute() {
            return value;
        }

        long computeDirect() {
            return compute();
        }
    }

    @Benchmark
    public long forkChild() {
        TrivialTask task = new TrivialTask(1L);
        task.fork();
        return task.join();
    }

    @Benchmark
    public long forkRoot() {
        return pool.invoke(new TrivialTask(1L));
    }

    @Benchmark
    public long doExecTrivial() {
        // doExec() e package-private em ForkJoinTask; medimos o compute() trivial
        // como proxy do custo adicional do advice no doExec.
        return new TrivialTask(2L).computeDirect();
    }

    @Benchmark
    public long cpuStream() {
        return LongStream.rangeClosed(1, 10_000).parallel()
                .map(n -> {
                    long acc = 0L;
                    for (long k = 0; k < 1000L; k++) {
                        acc += (n * 31L + k) % 97L;
                    }
                    return acc;
                })
                .sum();
    }
}