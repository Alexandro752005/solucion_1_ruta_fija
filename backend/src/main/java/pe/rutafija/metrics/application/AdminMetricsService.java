package pe.rutafija.metrics.application;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.LivenessState;
import org.springframework.stereotype.Service;
import pe.rutafija.metrics.api.AdminMetricsSnapshot;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.Reading;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.Scope;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.ServiceState;
import pe.rutafija.metrics.api.AdminMetricsSnapshot.Unit;

import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

@Service
public class AdminMetricsService {

    private static final double BYTES_PER_MIB = 1024.0 * 1024;
    private static final double NANOS_PER_MS = 1_000_000.0;

    private final MeterRegistry meters;
    private final ApplicationAvailability availability;
    private final Clock clock;
    private final LongSupplier heapMaximumBytes;
    private final LongSupplier monotonicNanos;

    @Autowired
    public AdminMetricsService(MeterRegistry meters, ApplicationAvailability availability, Clock clock) {
        this(meters, availability, clock, () -> ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax(),
                System::nanoTime);
    }

    AdminMetricsService(MeterRegistry meters, ApplicationAvailability availability, Clock clock,
                        LongSupplier heapMaximumBytes, LongSupplier monotonicNanos) {
        this.meters = meters;
        this.availability = availability;
        this.clock = clock;
        this.heapMaximumBytes = heapMaximumBytes;
        this.monotonicNanos = monotonicNanos;
    }

    public AdminMetricsSnapshot capture() {
        long start = monotonicNanos.getAsLong();
        var observedAt = clock.instant();
        var backend = liveness();
        // Boot's database health indicator performs I/O. There is no stored result to reuse here.
        var uptime = number(Unit.SECONDS, this::uptimeSeconds);
        var heap = number(Unit.MIB, () -> usedMemoryBytes("heap") / BYTES_PER_MIB);
        var heapMax = number(Unit.MIB, () -> heapMaximumBytes.getAsLong() / BYTES_PER_MIB);
        var nonHeap = number(Unit.MIB, () -> usedMemoryBytes("nonheap") / BYTES_PER_MIB);
        var cpu = number(Unit.PERCENT, this::processCpuPercent);
        var liveThreads = number(Unit.COUNT, () -> counterGauge("jvm.threads.live"));
        var maxConnections = number(Unit.COUNT, () -> counterGauge("hikaricp.connections.max"));
        var latency = number(Unit.MILLISECONDS, () -> (monotonicNanos.getAsLong() - start) / NANOS_PER_MS);
        return new AdminMetricsSnapshot(observedAt, Scope.SHARED_PLATFORM, backend, Reading.unavailable(Unit.STATE),
                uptime, heap, heapMax, nonHeap, cpu, liveThreads, maxConnections, latency);
    }

    private Reading<ServiceState> liveness() {
        try {
            var state = availability.getLivenessState();
            if (state == LivenessState.CORRECT) {
                return Reading.available(ServiceState.UP, Unit.STATE);
            }
            if (state == LivenessState.BROKEN) {
                return Reading.available(ServiceState.DOWN, Unit.STATE);
            }
        } catch (RuntimeException exception) {
            // Retain safe partial results even when one source cannot be read.
        }
        return Reading.unavailable(Unit.STATE);
    }

    private double uptimeSeconds() {
        TimeGauge gauge = meters.find("process.uptime").timeGauge();
        return gauge == null ? Double.NaN : gauge.value(TimeUnit.SECONDS);
    }

    private double processCpuPercent() {
        double fraction = singleGauge("process.cpu.usage");
        return fraction <= 1 ? fraction * 100 : Double.NaN;
    }

    private double counterGauge(String name) {
        double value = singleGauge(name);
        return Math.rint(value) == value ? value : Double.NaN;
    }

    private double singleGauge(String name) {
        Collection<Gauge> gauges = meters.find(name).gauges();
        return gauges.size() == 1 ? gauges.iterator().next().value() : Double.NaN;
    }

    private double usedMemoryBytes(String area) {
        Collection<Gauge> pools = meters.find("jvm.memory.used").tag("area", area).gauges();
        if (pools.isEmpty()) {
            return Double.NaN;
        }
        double total = 0;
        for (Gauge pool : pools) {
            double value = pool.value();
            if (!Double.isFinite(value) || value < 0) {
                return Double.NaN;
            }
            total += value;
        }
        return total;
    }

    private static Reading<Double> number(Unit unit, DoubleSupplier source) {
        try {
            double value = source.getAsDouble();
            if (Double.isFinite(value) && value >= 0) {
                return Reading.available(value, unit);
            }
        } catch (RuntimeException exception) {
            // Exception details remain internal and are not part of the DTO.
        }
        return Reading.unavailable(unit);
    }
}
