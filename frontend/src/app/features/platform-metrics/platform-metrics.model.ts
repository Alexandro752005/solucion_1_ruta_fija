type Unit = 'STATE' | 'SECONDS' | 'MIB' | 'PERCENT' | 'COUNT' | 'MILLISECONDS';

export type Reading = {
  readonly status: 'AVAILABLE' | 'NOT_AVAILABLE';
  readonly value: number | 'UP' | 'DOWN' | null;
  readonly unit: Unit;
};

const UNITS = {
  backend: 'STATE',
  database: 'STATE',
  uptimeSeconds: 'SECONDS',
  heapUsedMiB: 'MIB',
  heapMaxMiB: 'MIB',
  nonHeapUsedMiB: 'MIB',
  processCpuPercent: 'PERCENT',
  liveThreads: 'COUNT',
  poolMaxConnections: 'COUNT',
  collectionLatencyMs: 'MILLISECONDS',
} as const satisfies Record<string, Unit>;

export type MetricKey = keyof typeof UNITS;
export type Snapshot = Partial<Record<MetricKey, Reading>> & {
  readonly observedAt: string;
  readonly scope: 'SHARED_PLATFORM';
};

const LABELS = { STATE: '', SECONDS: 's', MIB: 'MiB', PERCENT: '%', COUNT: '', MILLISECONDS: 'ms' } as const;
const NUMBER_FORMAT = new Intl.NumberFormat('es-PE', { maximumFractionDigits: 2 });
const SMALL_FORMAT = new Intl.NumberFormat('es-PE', { notation: 'scientific', maximumSignificantDigits: 3 });
const OBSERVED_AT = /^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:\d{2})$/;

export const TRENDS = {
  collectionLatencyMs: { label: 'Tiempo de lectura en el backend', unit: 'ms', tone: 'latency' },
  processCpuPercent: { label: 'CPU del proceso Java', unit: '%', tone: 'cpu' },
  heapUsedMiB: { label: 'Memoria heap usada', unit: 'MiB', tone: 'heap' },
  nonHeapUsedMiB: { label: 'Memoria no heap', unit: 'MiB', tone: 'non-heap' },
  liveThreads: { label: 'Hilos vivos de la JVM', unit: 'hilos', tone: 'threads' },
} as const;

export type TrendKey = keyof typeof TRENDS;

export function parseObservedAt(value: unknown): { timestamp: number; instant: bigint } | null {
  if (typeof value !== 'string') return null;
  const match = OBSERVED_AT.exec(value);
  if (!match) return null;
  const [, seconds, fraction = '', zone] = match;
  const utcSeconds = Date.parse(seconds + 'Z');
  const time = Date.parse(seconds + zone);
  if (!Number.isFinite(time) || !Number.isFinite(utcSeconds)
    || new Date(utcSeconds).toISOString().slice(0, 19) !== seconds) return null;
  const nanos = BigInt(fraction.padEnd(9, '0'));
  return { timestamp: time + Math.floor(Number(nanos) / 1_000_000), instant: BigInt(time) * 1_000_000n + nanos };
}

export function validSnapshot(value: unknown): value is Snapshot {
  return typeof value === 'object' && value !== null
    && 'scope' in value && value.scope === 'SHARED_PLATFORM'
    && 'observedAt' in value && parseObservedAt(value.observedAt) !== null;
}

type State = 'UP' | 'DOWN';
type MetricValue<T extends MetricKey> = T extends 'backend' | 'database' ? State : number;
type MetricReading<T extends MetricKey> =
  | { status: 'valid'; value: MetricValue<T> }
  | { status: 'missing' }
  | { status: 'invalid' };

export function readMetric<K extends MetricKey>(snapshot: Snapshot | null, key: K): MetricReading<K> {
  const reading = snapshot?.[key];
  if (reading == null || reading.status === 'NOT_AVAILABLE') return { status: 'missing' };
  if (reading.status !== 'AVAILABLE' || reading.unit !== UNITS[key]) return { status: 'invalid' };
  const value = reading.value;
  if (reading.unit === 'STATE') {
    return value === 'UP' || value === 'DOWN' ? { status: 'valid', value: value as MetricValue<K> } : { status: 'invalid' };
  }
  if (typeof value !== 'number' || !Number.isFinite(value) || value < 0
    || (reading.unit === 'PERCENT' && value > 100)
    || (reading.unit === 'COUNT' && !Number.isInteger(value))) return { status: 'invalid' };
  return { status: 'valid', value: value as MetricValue<K> };
}

export function metricLabel(snapshot: Snapshot | null, key: MetricKey, exact = false): string {
  const reading = readMetric(snapshot, key);
  if (reading.status === 'missing') return 'No disponible';
  if (reading.status === 'invalid') {
    const raw = snapshot?.[key];
    if (raw?.status === 'AVAILABLE' && typeof raw.value === 'number' && Number.isFinite(raw.value)) {
      const rendered = exact ? String(raw.value).replace('.', ',') : formatNumber(raw.value);
      const unit = LABELS[raw.unit];
      return 'Dato inválido (' + rendered + (unit ? ' ' + unit : '') + ')';
    }
    return 'Dato inválido';
  }
  if (reading.value === 'UP') return 'Operativo';
  if (reading.value === 'DOWN') return 'No operativo';
  return formatMetricValue(key, reading.value, exact);
}

export function formatNumber(value: number): string {
  return (value > 0 && value < 0.01 ? SMALL_FORMAT : NUMBER_FORMAT).format(value);
}

export function formatMetricValue(key: MetricKey, value: number, exact = false): string {
  const rendered = exact ? String(value).replace('.', ',') : formatNumber(value);
  const unit = LABELS[UNITS[key]];
  return unit ? rendered + ' ' + unit : rendered;
}

export function heapUsage(snapshot: Snapshot | null): { used: number; max: number; remaining: number; percent: number } | null {
  const used = readMetric(snapshot, 'heapUsedMiB');
  const max = readMetric(snapshot, 'heapMaxMiB');
  if (used.status !== 'valid' || max.status !== 'valid' || max.value <= 0 || used.value > max.value) return null;
  return { used: used.value, max: max.value, remaining: max.value - used.value, percent: used.value / max.value * 100 };
}

// A partial arc is one SVG arc command. A full ring needs two semicircles because
// an arc with coincident start and end coordinates is empty in SVG.
export function gaugeArc(percent: number, cx: number, cy: number, radius: number, kind: 'ring' | 'half'): string | null {
  if (!Number.isFinite(percent) || percent <= 0 || percent > 100) return null;
  const arc = 'A ' + radius + ' ' + radius + ' 0 ';
  if (kind === 'ring' && percent === 100) {
    return 'M ' + cx + ' ' + (cy - radius) + ' ' + arc + '0 1 ' + cx + ' ' + (cy + radius)
      + ' ' + arc + '0 1 ' + cx + ' ' + (cy - radius);
  }
  const startX = kind === 'ring' ? cx : cx - radius;
  const startY = kind === 'ring' ? cy - radius : cy;
  const angle = kind === 'ring' ? (percent / 100 * 2 - 0.5) * Math.PI : (1 + percent / 100) * Math.PI;
  const endX = kind === 'half' && percent === 100 ? cx + radius : cx + radius * Math.cos(angle);
  const endY = kind === 'half' && percent === 100 ? cy : cy + radius * Math.sin(angle);
  const large = kind === 'ring' && percent > 50 ? 1 : 0;
  return 'M ' + startX + ' ' + startY + ' ' + arc + large + ' 1 ' + endX + ' ' + endY;
}
