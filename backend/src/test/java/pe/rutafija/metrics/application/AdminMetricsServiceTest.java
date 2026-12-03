package pe.rutafija.metrics.application;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.LivenessState;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.Reading;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.Scope;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.ServiceState;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.Unit;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdminMetricsServiceTest {

    private static final Instant OBSERVED = Instant.parse("2026-12-02T14:12:00Z");
    private static final long MIB = 1_048_576;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ApplicationAvailability availability = mock(ApplicationAvailability.class);

    @AfterEach
    void closeRegistry() {
        meters.close();
    }

    @Test
    void returnsLivePlatformReadingsWithExpectedUnits() {
        when(availability.getLivenessState()).thenReturn(LivenessState.CORRECT);
        TimeGauge.builder("process.uptime", () -> 123_450.0, TimeUnit.MILLISECONDS).strongReference(true).register(meters);
        gauge("process.cpu.usage", () -> 0.375);
        gauge("jvm.threads.live", () -> 43);
        gauge("hikaricp.connections.max", () -> 10, "pool", "private-pool");
        gauge("jvm.memory.used", () -> 5 * MIB / 2.0, "area", "heap", "id", "first");
        gauge("jvm.memory.used", () -> MIB / 2.0, "area", "heap", "id", "second");
        gauge("jvm.memory.used", () -> 2 * MIB, "area", "nonheap", "id", "other");
        gauge("jvm.memory.max", () -> -1, "area", "heap", "id", "unknown");

        var result = service(() -> 16 * MIB).capture();
        assertThat(result.observedAt()).isEqualTo(OBSERVED);
        assertThat(result.scope()).isEqualTo(Scope.SHARED_PLATFORM);
        assertThat(result.backend()).isEqualTo(Reading.available(ServiceState.UP, Unit.STATE));
        assertThat(result.database()).isEqualTo(Reading.unavailable(Unit.STATE));
        assertThat(result.uptimeSeconds()).isEqualTo(Reading.available(123.45, Unit.SECONDS));
        assertThat(result.heapUsedMiB()).isEqualTo(Reading.available(3.0, Unit.MIB));
        assertThat(result.heapMaxMiB()).isEqualTo(Reading.available(16.0, Unit.MIB));
        assertThat(result.nonHeapUsedMiB()).isEqualTo(Reading.available(2.0, Unit.MIB));
        assertThat(result.processCpuPercent()).isEqualTo(Reading.available(37.5, Unit.PERCENT));
        assertThat(result.liveThreads()).isEqualTo(Reading.available(43.0, Unit.COUNT));
        assertThat(result.poolMaxConnections()).isEqualTo(Reading.available(10.0, Unit.COUNT));
        assertThat(result.collectionLatencyMs()).isEqualTo(Reading.available(0.75, Unit.MILLISECONDS));
    }

    @Test
    void distinguishesMissingAndInvalidSourcesFromMeasuredZero() {
        when(availability.getLivenessState()).thenReturn(LivenessState.BROKEN);
        gauge("process.cpu.usage", () -> 0);
        gauge("jvm.threads.live", () -> 4.5);
        gauge("jvm.memory.used", () -> Double.POSITIVE_INFINITY, "area", "heap", "id", "first");
        gauge("jvm.memory.used", () -> -1, "area", "nonheap", "id", "second");

        var result = service(() -> -1).capture();
        assertThat(result.backend()).isEqualTo(Reading.available(ServiceState.DOWN, Unit.STATE));
        assertThat(result.processCpuPercent()).isEqualTo(Reading.available(0.0, Unit.PERCENT));
        assertThat(result.liveThreads()).isEqualTo(Reading.unavailable(Unit.COUNT));
        assertThat(result.poolMaxConnections()).isEqualTo(Reading.unavailable(Unit.COUNT));
        assertThat(result.heapUsedMiB()).isEqualTo(Reading.unavailable(Unit.MIB));
        assertThat(result.heapMaxMiB()).isEqualTo(Reading.unavailable(Unit.MIB));
        assertThat(result.nonHeapUsedMiB()).isEqualTo(Reading.unavailable(Unit.MIB));
        assertThat(result.uptimeSeconds()).isEqualTo(Reading.unavailable(Unit.SECONDS));
    }

    @Test
    void toleratesPartialFailureAndRejectsAmbiguousPoolAndOutOfRangeCpu() {
        when(availability.getLivenessState()).thenThrow(new IllegalStateException("private detail"));
        gauge("process.cpu.usage", () -> 1.01);
        gauge("jvm.threads.live", () -> 7);
        gauge("hikaricp.connections.max", () -> 3, "pool", "one");
        gauge("hikaricp.connections.max", () -> 9, "pool", "two");

        var result = service(() -> { throw new IllegalStateException("private detail"); }).capture();
        assertThat(result.backend()).isEqualTo(Reading.unavailable(Unit.STATE));
        assertThat(result.heapMaxMiB()).isEqualTo(Reading.unavailable(Unit.MIB));
        assertThat(result.processCpuPercent()).isEqualTo(Reading.unavailable(Unit.PERCENT));
        assertThat(result.poolMaxConnections()).isEqualTo(Reading.unavailable(Unit.COUNT));
        assertThat(result.liveThreads()).isEqualTo(Reading.available(7.0, Unit.COUNT));
    }

    @Test
    void readsEachSnapshotAgainWithoutRetainingSeries() {
        var source = new AtomicLong(100);
        gauge("jvm.threads.live", source::doubleValue);
        var service = service(() -> 16 * MIB);
        assertThat(service.capture().liveThreads().value()).isEqualTo(100.0);
        source.addAndGet(4);
        assertThat(service.capture().liveThreads().value()).isEqualTo(104.0);
    }

    private AdminMetricsService service(LongSupplier heapMaximum) {
        var nanos = new AtomicLong(0);
        return new AdminMetricsService(meters, availability, Clock.fixed(OBSERVED, ZoneOffset.UTC),
                heapMaximum, () -> nanos.getAndAdd(750_000));
    }

    private void gauge(String name, DoubleSupplier value, String... tags) {
        Gauge.builder(name, value, DoubleSupplier::getAsDouble).tags(tags).strongReference(true).register(meters);
    }
}
