package aussie.benchmark;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

import aussie.core.model.lifecycle.LifecycleConfig;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
public class LifecycleBenchmark {
    @Param({"none", "service", "endpoint"})
    String level;

    LifecycleConfig lifecycle;
    final Instant now = Instant.parse("2026-12-01T00:00:00Z");

    @Setup
    public void setup() {
        final var service =
                new LifecycleConfig("2027-01-01T00:00:00Z", "2027-07-01T00:00:00Z", "https://example.com/migrate");
        lifecycle = switch (level) {
            case "service" -> service;
            case "endpoint" -> new LifecycleConfig(null, "2027-04-01T00:00:00Z", null).inherit(service);
            default -> LifecycleConfig.EMPTY;
        };
    }

    @Benchmark
    public void evaluateAndFormat(Blackhole bh) {
        bh.consume(lifecycle.isSunset(now));
        bh.consume(lifecycle.headers());
    }
}
