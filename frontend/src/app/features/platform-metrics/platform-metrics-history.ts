import { Snapshot, TrendKey, parseObservedAt, readMetric } from './platform-metrics.model';

const MAX_OBSERVATIONS = 60;
// Presentation thresholds describe this local history, not availability.
const COVERAGE_GAP_NS = 90_000_000_000n;
export const STALE_SECONDS = 120;

type Observation = {
  readonly timestamp: number;
  readonly instant: bigint;
  readonly snapshot: Snapshot;
  readonly breakBefore: boolean;
};

export type MetricsHistory = {
  readonly observations: readonly Observation[];
  readonly lastUptime: number | null;
  readonly restartDetected: boolean;
  readonly pendingBreak: boolean;
};

export function createHistory(): MetricsHistory {
  return { observations: [], lastUptime: null, restartDetected: false, pendingBreak: false };
}

export function breakCoverage(history: MetricsHistory): MetricsHistory {
  return history.pendingBreak ? history : { ...history, pendingBreak: true };
}

export function appendObservation(history: MetricsHistory, snapshot: Snapshot): MetricsHistory {
  const cut = parseObservedAt(snapshot.observedAt);
  if (!cut || snapshot.scope !== 'SHARED_PLATFORM') return history;
  const last = history.observations.at(-1);
  if (last && cut.instant <= last.instant) return history;

  const reading = readMetric(snapshot, 'uptimeSeconds');
  const uptime = reading.status === 'valid' ? reading.value : null;
  const reset = uptime !== null && history.lastUptime !== null && uptime < history.lastUptime;
  const breakBefore = !reset && last !== undefined
    && (history.pendingBreak || cut.instant - last.instant > COVERAGE_GAP_NS);
  const current: Observation = { ...cut, snapshot, breakBefore };
  return {
    observations: reset ? [current] : [...history.observations.slice(1 - MAX_OBSERVATIONS), current],
    lastUptime: uptime ?? history.lastUptime,
    restartDetected: reset || history.restartDetected,
    pendingBreak: false,
  };
}

export type SeriesPoint = {
  readonly id: string;
  readonly timestamp: number;
  readonly observedAt: string;
  readonly value: number | null;
  readonly status: 'valid' | 'missing' | 'invalid';
  readonly x: number;
  readonly y: number | null;
  readonly breakBefore: boolean;
};

export function buildSeries(history: MetricsHistory, key: TrendKey, width: number, height: number): {
  readonly points: readonly SeriesPoint[];
  readonly segments: readonly (readonly SeriesPoint[])[];
  readonly minimum: number;
  readonly maximum: number;
  readonly axis: readonly number[];
  readonly validCount: number;
} {
  const samples = history.observations.map(observation => ({ observation, reading: readMetric(observation.snapshot, key) }));
  const first = history.observations[0]?.instant ?? 0n;
  const last = history.observations.at(-1)?.instant ?? first;
  const span = Number(last - first);
  const values = samples.flatMap(({ reading }) => reading.status === 'valid' ? [reading.value] : []);
  const maximum = key === 'processCpuPercent' ? 100 : Math.max(1, ...values);
  const points = samples.map(({ observation, reading }): SeriesPoint => ({
    id: String(observation.instant),
    timestamp: observation.timestamp,
    observedAt: observation.snapshot.observedAt,
    value: reading.status === 'valid' ? reading.value : null,
    status: reading.status,
    x: span === 0 ? width / 2 : Number(observation.instant - first) / span * width,
    y: reading.status === 'valid' ? height * (1 - reading.value / maximum) : null,
    breakBefore: observation.breakBefore,
  }));

  const segments: SeriesPoint[][] = [];
  let current: SeriesPoint[] = [];
  for (const point of points) {
    if (point.breakBefore || point.value === null) current = [];
    if (point.value !== null) {
      if (!current.length) segments.push(current);
      current.push(point);
    }
  }
  const midpoint = key === 'liveThreads' ? Math.floor(maximum / 2) : maximum / 2;
  const axis = midpoint === 0 ? [maximum, 0] : [maximum, midpoint, 0];
  return { points, segments, minimum: 0, maximum, axis, validCount: values.length };
}
