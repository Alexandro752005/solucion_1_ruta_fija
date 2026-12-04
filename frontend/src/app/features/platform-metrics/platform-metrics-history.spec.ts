import { describe, expect, it } from 'vitest';

import { appendObservation, breakCoverage, buildSeries, createHistory } from './platform-metrics-history';
import type { Reading, Snapshot } from './platform-metrics.model';

const origin = Date.parse('2026-12-02T19:00:00Z');
const observedAt = (seconds: number) => new Date(origin + seconds * 1000).toISOString();
const reading = (value: number, unit: Reading['unit']): Reading => ({ status: 'AVAILABLE', value, unit });
const sample = (seconds: number, cpu: Reading = reading(10, 'PERCENT'), uptime = 1000 + seconds): Snapshot => ({
  scope: 'SHARED_PLATFORM',
  observedAt: observedAt(seconds),
  processCpuPercent: cpu,
  uptimeSeconds: reading(uptime, 'SECONDS'),
});

describe('Historial de métricas en memoria', () => {
  it('deduplica por observedAt y no reemplaza la observación actual por una tardía', () => {
    let history = createHistory();
    history = appendObservation(history, sample(60, reading(18, 'PERCENT')));
    history = appendObservation(history, sample(60, reading(88, 'PERCENT')));
    history = appendObservation(history, sample(30, reading(99, 'PERCENT')));
    expect(history.observations).toHaveLength(1);
    expect(history.observations[0]?.snapshot.observedAt).toBe(observedAt(60));
    expect(history.observations[0]?.snapshot.processCpuPercent?.value).toBe(18);
    expect(history.restartDetected).toBe(false);
  });

  it('retiene las últimas 60 observaciones y descarta la primera al recibir la 61', () => {
    let history = createHistory();
    for (let index = 0; index <= 60; index++) {
      history = appendObservation(history, sample(index * 60));
    }
    expect(history.observations).toHaveLength(60);
    expect(history.observations[0]?.snapshot.observedAt).toBe(observedAt(60));
    expect(history.observations.at(-1)?.snapshot.observedAt).toBe(observedAt(60 * 60));
  });

  it('abre una serie de otra ejecución si una lectura más reciente reduce el uptime', () => {
    let history = createHistory();
    history = appendObservation(history, sample(0));
    history = appendObservation(history, sample(60, reading(20, 'PERCENT')));
    history = appendObservation(history, sample(120, reading(1, 'PERCENT'), 6));
    expect(history.restartDetected).toBe(true);
    expect(history.observations.map(({ snapshot }) => snapshot.observedAt)).toEqual([observedAt(120)]);
    expect(buildSeries(history, 'processCpuPercent', 320, 140).points).toHaveLength(1);
  });

  it('representa cero como punto real sin trazo cuando solo existe una lectura válida', () => {
    const history = appendObservation(createHistory(), sample(0, reading(0, 'PERCENT')));
    const series = buildSeries(history, 'processCpuPercent', 320, 140);
    expect(series.points).toHaveLength(1);
    expect(series.points[0]).toEqual(expect.objectContaining({ value: 0, observedAt: observedAt(0) }));
    expect(Number.isFinite(series.points[0]?.x)).toBe(true);
    expect(Number.isFinite(series.points[0]?.y)).toBe(true);
    expect(series.segments.every((segment) => segment.length <= 1)).toBe(true);
  });

  it('ubica puntos por la distancia temporal real y no por el índice', () => {
    let history = createHistory();
    for (const [seconds, cpu] of [[0, 12], [30, 26], [90, 14]] as const) {
      history = appendObservation(history, sample(seconds, reading(cpu, 'PERCENT')));
    }
    const { points } = buildSeries(history, 'processCpuPercent', 320, 140);
    const [first, middle, last] = points;
    expect(first).toBeDefined();
    expect(middle).toBeDefined();
    expect(last).toBeDefined();
    expect((middle!.x - first!.x) / (last!.x - first!.x)).toBeCloseTo(1 / 3, 4);
  });

  it('deja discontinuidades ante lecturas ausentes e inválidas', () => {
    let history = createHistory();
    const values = [
      reading(0, 'PERCENT'), reading(20, 'PERCENT'),
      { status: 'NOT_AVAILABLE', unit: 'PERCENT', value: null } as const,
      reading(35, 'PERCENT'), reading(42, 'PERCENT'),
      reading(110, 'PERCENT'),
      reading(40, 'PERCENT'), reading(12, 'PERCENT'),
    ];
    for (const [index, cpu] of values.entries()) {
      history = appendObservation(history, sample(index * 60, cpu));
    }
    const { points, segments } = buildSeries(history, 'processCpuPercent', 320, 140);
    expect(points.filter((point) => point.status === 'valid').map((point) => point.value)).toEqual([0, 20, 35, 42, 40, 12]);
    expect(segments.map((segment) => segment.length)).toEqual([2, 2, 2]);
  });

  it('corta el trazo al perder cobertura y ante un hueco temporal', () => {
    let history = createHistory();
    for (const seconds of [0, 30]) history = appendObservation(history, sample(seconds));
    history = breakCoverage(history);
    for (const seconds of [60, 90, 690, 720]) history = appendObservation(history, sample(seconds));
    expect(history.observations).toHaveLength(6);
    expect(buildSeries(history, 'processCpuPercent', 320, 140).segments.map((segment) => segment.length))
      .toEqual([2, 2, 2]);
  });
});
