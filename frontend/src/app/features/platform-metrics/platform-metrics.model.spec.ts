import { describe, expect, it } from 'vitest';

import { gaugeArc, heapUsage, metricLabel, readMetric, validSnapshot } from './platform-metrics.model';
import type { MetricKey, Reading, Snapshot } from './platform-metrics.model';

const timestamp = '2026-12-02T19:00:00Z';
const snapshot = (readings: Partial<Record<MetricKey, Reading>> = {}): Snapshot => ({
  observedAt: timestamp,
  scope: 'SHARED_PLATFORM',
  ...readings,
});

describe('Contrato visual de métricas', () => {
  it('acepta un corte parcial de la plataforma y rechaza fecha o scope inválidos', () => {
    expect(validSnapshot(snapshot())).toBe(true);
    expect(validSnapshot({ ...snapshot(), observedAt: 'sin fecha' })).toBe(false);
    expect(validSnapshot({ ...snapshot(), scope: 'TENANT' })).toBe(false);
    expect(validSnapshot({ ...snapshot(), observedAt: 0 })).toBe(false);
    expect(validSnapshot(null)).toBe(false);
  });

  it('distingue cero, ausencia e indisponibilidad de valores inválidos', () => {
    expect(readMetric(snapshot(), 'liveThreads')).toEqual({ status: 'missing' });
    expect(readMetric(snapshot({ liveThreads: { status: 'NOT_AVAILABLE', value: null, unit: 'COUNT' } }), 'liveThreads'))
      .toEqual({ status: 'missing' });
    expect(readMetric(snapshot({ liveThreads: { status: 'AVAILABLE', value: 0, unit: 'COUNT' } }), 'liveThreads'))
      .toEqual({ status: 'valid', value: 0 });
    expect(readMetric(snapshot({ liveThreads: { status: 'AVAILABLE', value: 2.5, unit: 'COUNT' } }), 'liveThreads'))
      .toEqual({ status: 'invalid' });
    expect(readMetric(snapshot({ liveThreads: { status: 'AVAILABLE', value: 7, unit: 'MILLISECONDS' } }), 'liveThreads'))
      .toEqual({ status: 'invalid' });
    expect(readMetric(snapshot({ nonHeapUsedMiB: { status: 'AVAILABLE', value: Number.NaN, unit: 'MIB' } }), 'nonHeapUsedMiB'))
      .toEqual({ status: 'invalid' });
  });

  it('representa UP y DOWN explícitos y mantiene independiente un estado no disponible', () => {
    const states = snapshot({
      backend: { status: 'AVAILABLE', value: 'DOWN', unit: 'STATE' },
      database: { status: 'NOT_AVAILABLE', value: null, unit: 'STATE' },
    });
    expect(readMetric(states, 'backend')).toEqual({ status: 'valid', value: 'DOWN' });
    expect(readMetric(states, 'database')).toEqual({ status: 'missing' });
    expect(readMetric(snapshot({ backend: { status: 'AVAILABLE', value: 'UP', unit: 'STATE' } }), 'backend'))
      .toEqual({ status: 'valid', value: 'UP' });
  });

  it.each([
    [0, 'valid'], [100, 'valid'], [37.5, 'valid'],
    [-0.5, 'invalid'], [100.1, 'invalid'], [Infinity, 'invalid'],
  ] as const)('clasifica correctamente CPU %s como %s', (value, status) => {
    expect(readMetric(snapshot({ processCpuPercent: { status: 'AVAILABLE', value, unit: 'PERCENT' } }), 'processCpuPercent').status)
      .toBe(status);
  });

  it('muestra el valor numérico recibido cuando está fuera del rango válido', () => {
    expect(metricLabel(snapshot({ processCpuPercent: { status: 'AVAILABLE', value: 102, unit: 'PERCENT' } }), 'processCpuPercent'))
      .toBe('Dato inválido (102 %)');
    expect(metricLabel(snapshot({ liveThreads: { status: 'AVAILABLE', value: 2.5, unit: 'COUNT' } }), 'liveThreads'))
      .toBe('Dato inválido (2.5)');
  });
  it('deriva proporción y margen del máximo de heap y conserva los absolutos', () => {
    const first = { status: 'AVAILABLE', value: 48, unit: 'MIB' } as const;
    const second = { status: 'AVAILABLE', value: 128, unit: 'MIB' } as const;
    const readings = snapshot({ heapUsedMiB: first, heapMaxMiB: second });
    expect(heapUsage(readings)).toEqual({ used: 48, max: 128, remaining: 80, percent: 37.5 });
    expect(heapUsage(snapshot({ heapUsedMiB: { ...first, value: 0 }, heapMaxMiB: second })))
      .toEqual({ used: 0, max: 128, remaining: 128, percent: 0 });
    expect(heapUsage(snapshot({ heapUsedMiB: second, heapMaxMiB: second })))
      .toEqual({ used: 128, max: 128, remaining: 0, percent: 100 });
  });

  it('omite proporción si falta el máximo, es cero o queda por debajo del uso', () => {
    const used = { status: 'AVAILABLE', value: 48, unit: 'MIB' } as const;
    const max = { status: 'AVAILABLE', value: 0, unit: 'MIB' } as const;
    for (const readings of [
      snapshot({ heapUsedMiB: used }),
      snapshot({ heapUsedMiB: used, heapMaxMiB: max }),
      snapshot({ heapUsedMiB: used, heapMaxMiB: { ...max, value: 47 } }),
    ]) {
      expect(heapUsage(readings)).toBeNull();
      expect(readMetric(readings, 'heapUsedMiB')).toEqual({ status: 'valid', value: 48 });
    }
  });

  it('dibuja arcos proporcionales sin relleno artificial para cero o proporciones inválidas', () => {
    for (const value of [0, -1, 101, Number.NaN]) {
      expect(gaugeArc(value, 50, 50, 40, 'ring')).toBeNull();
      expect(gaugeArc(value, 50, 50, 40, 'half')).toBeNull();
    }
    expect(gaugeArc(25, 50, 50, 40, 'half')).not.toBe(gaugeArc(100, 50, 50, 40, 'half'));
    expect(gaugeArc(100, 50, 50, 40, 'ring')?.match(/\bA\b/g)).toHaveLength(2);
    expect(gaugeArc(100, 50, 50, 40, 'half')?.match(/\bA\b/g)).toHaveLength(1);
  });
});
