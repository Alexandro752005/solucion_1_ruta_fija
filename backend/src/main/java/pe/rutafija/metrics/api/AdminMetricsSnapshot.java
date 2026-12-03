package pe.rutafija.metrics.api;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

public record AdminMetricsSnapshot(
        Instant observedAt,
        Scope scope,
        Reading<ServiceState> backend,
        Reading<ServiceState> database,
        Reading<Double> uptimeSeconds,
        Reading<Double> heapUsedMiB,
        Reading<Double> heapMaxMiB,
        Reading<Double> nonHeapUsedMiB,
        Reading<Double> processCpuPercent,
        Reading<Double> liveThreads,
        Reading<Double> poolMaxConnections,
        Reading<Double> collectionLatencyMs
) {
    public enum Scope { SHARED_PLATFORM }

    public enum ServiceState { UP, DOWN }

    public enum Status { AVAILABLE, NOT_AVAILABLE }

    public enum Unit { STATE, SECONDS, MIB, PERCENT, COUNT, MILLISECONDS }

    public record Reading<T>(Status status, @JsonInclude(JsonInclude.Include.ALWAYS) T value, Unit unit) {
        public static <T> Reading<T> available(T value, Unit unit) {
            return new Reading<>(Status.AVAILABLE, value, unit);
        }

        public static <T> Reading<T> unavailable(Unit unit) {
            return new Reading<>(Status.NOT_AVAILABLE, null, unit);
        }
    }
}
