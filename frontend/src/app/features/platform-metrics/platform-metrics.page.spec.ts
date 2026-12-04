import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { AuthSessionService } from '../../core/auth/auth-session.service';
import { SessionUser } from '../../core/auth/auth.models';
import { PlatformMetricsPage } from './platform-metrics.page';

const url = '/api/v1/admin/metrics';
const sample = {
  observedAt: '2026-12-02T19:00:00Z',
  scope: 'SHARED_PLATFORM',
  backend: { status: 'AVAILABLE', value: 'UP', unit: 'STATE' },
  database: { status: 'NOT_AVAILABLE', value: null, unit: 'STATE' },
  uptimeSeconds: { status: 'AVAILABLE', value: 3100, unit: 'SECONDS' },
  heapUsedMiB: { status: 'AVAILABLE', value: 48, unit: 'MIB' },
  heapMaxMiB: { status: 'AVAILABLE', value: 128, unit: 'MIB' },
  processCpuPercent: { status: 'AVAILABLE', value: 0, unit: 'PERCENT' },
  nonHeapUsedMiB: { status: 'AVAILABLE', value: 0, unit: 'MIB' },
  liveThreads: { status: 'AVAILABLE', value: 0, unit: 'COUNT' },
  poolMaxConnections: { status: 'AVAILABLE', value: 0, unit: 'COUNT' },
  collectionLatencyMs: { status: 'AVAILABLE', value: 0, unit: 'MILLISECONDS' },
};

describe('Métricas de plataforma ADMIN', () => {
  let fixture: ComponentFixture<PlatformMetricsPage>;
  let http: HttpTestingController;
  let button: HTMLButtonElement;
  let user: ReturnType<typeof signal<SessionUser | null>>;
  let authenticated: ReturnType<typeof signal<boolean>>;
  let lifecycle: ReturnType<typeof signal<number>>;
  let hidden: boolean;

  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-12-02T19:00:05Z'));
    hidden = false;
    vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
    user = signal({ id: 'admin-test', role: 'ADMIN', organizationId: 'org-test', fullName: 'Admin de prueba' });
    authenticated = signal(true);
    lifecycle = signal(1);
    TestBed.configureTestingModule({
      imports: [PlatformMetricsPage],
      providers: [
        provideHttpClient(), provideHttpClientTesting(),
        { provide: AuthSessionService, useValue: { isAuthenticated: authenticated, user, lifecycleVersion: lifecycle } },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(PlatformMetricsPage);
    fixture.detectChanges();
    button = fixture.nativeElement.querySelector('button');
  });

  afterEach(() => {
    fixture.destroy();
    http.verify();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  const pageText = () => (fixture.nativeElement as HTMLElement).textContent!;
  const finishInitial = () => {
    http.expectOne({ method: 'GET', url }).flush(sample);
    fixture.detectChanges();
  };
  const toggleVisibility = (next: boolean) => {
    hidden = next;
    document.dispatchEvent(new Event('visibilitychange'));
    fixture.detectChanges();
  };

  it('informa carga y muestra lecturas reales, unidades, dato ausente y corte', () => {
    expect(pageText()).toContain('Cargando métricas');
    expect(button.disabled).toBe(true);
    finishInitial();
    expect(pageText()).toContain('Operativo');
    expect(pageText()).toContain('48 MiB');
    expect(pageText()).toContain('No disponible');
    expect(fixture.nativeElement.querySelector('time').dateTime).toBe(sample.observedAt);
    expect(fixture.nativeElement.querySelector('[data-chart="heap"] [data-gauge-track]')).not.toBeNull();
  });

  it('conserva la última lectura tras un fallo y reanuda el ciclo con un éxito manual', () => {
    finishInitial();
    button.click();
    http.expectOne(url).flush({}, { status: 503, statusText: 'Unavailable' });
    fixture.detectChanges();
    expect(pageText()).toContain('No se pudo actualizar');
    expect(pageText()).toContain('antigüedad 5 s');
    vi.advanceTimersByTime(60_000);
    http.expectNone(url);
    button.click();
    http.expectOne(url).flush({ ...sample, observedAt: '2026-12-02T19:01:05Z' });
    fixture.detectChanges();
    expect(pageText()).not.toContain('No se pudo actualizar');
    vi.advanceTimersByTime(60_000);
    http.expectOne(url);
  });

  it('no usa una medición inventada al fallar la carga inicial', () => {
    http.expectOne(url).flush({}, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(pageText()).toContain('No se pudieron cargar las métricas');
    expect(fixture.nativeElement.querySelector('.overview-grid')).toBeNull();
    expect(button.disabled).toBe(false);
  });

  it('limita a una solicitud, cancela cuando se oculta y detiene al destruir', () => {
    const first = http.expectOne(url);
    button.click();
    vi.advanceTimersByTime(60_000);
    http.expectNone(url);
    toggleVisibility(true);
    expect(first.cancelled).toBe(true);
    vi.advanceTimersByTime(120_000);
    http.expectNone(url);
    toggleVisibility(false);
    const resumed = http.expectOne(url);
    fixture.destroy();
    expect(resumed.cancelled).toBe(true);
    vi.advanceTimersByTime(120_000);
    http.expectNone(url);
  });

  it('descarta lecturas y cancela peticiones cuando cambia el contexto ADMIN', () => {
    finishInitial();
    button.click();
    const oldRequest = http.expectOne(url);
    user.set({ ...user()!, organizationId: 'another-test-org' });
    lifecycle.update(value => value + 1);
    fixture.detectChanges();
    expect(oldRequest.cancelled).toBe(true);
    expect(pageText()).not.toContain('48 MiB');
    http.expectOne(url).flush(sample);
    authenticated.set(false);
    fixture.detectChanges();
    vi.advanceTimersByTime(120_000);
    http.expectNone(url);
    expect(pageText()).not.toContain('48 MiB');
    expect(pageText()).toContain('Esperando la primera lectura');
  });

  it('borra datos y detiene la actualización tras una denegación de acceso', () => {
    finishInitial();
    button.click();
    http.expectOne(url).flush({}, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expect(pageText()).toContain('El acceso a métricas ya no está disponible');
    expect(pageText()).not.toContain('48 MiB');
    expect(button.disabled).toBe(true);
    vi.advanceTimersByTime(120_000);
    http.expectNone(url);
  });

  it('distingue cero de ausencia y dibuja cero sin un relleno ficticio', () => {
    finishInitial();
    expect(pageText()).toContain('0 %');
    expect(fixture.nativeElement.querySelector('[data-chart="heap"] [data-gauge-fill]')).not.toBeNull();
    expect(fixture.nativeElement.querySelector('[data-chart="cpu"] [data-gauge-track]')).not.toBeNull();
    expect(fixture.nativeElement.querySelector('[data-chart="cpu"] [data-gauge-fill]')).toBeNull();
    expect(pageText()).toContain('No se recibió un estado válido.');
    expect(pageText()).toContain('Cantidad observada');
  });

  it('mantiene visible CPU fuera de rango y omite el medidor', () => {
    http.expectOne(url).flush({ ...sample, processCpuPercent: { ...sample.processCpuPercent, value: 102 } });
    fixture.detectChanges();
    expect(pageText()).toContain('Dato inválido (102 %)');
    expect(fixture.nativeElement.querySelector('[data-chart="cpu"]')).toBeNull();
  });
  it('conserva heap usado al faltar máximo y omite proporción ante inconsistencias', () => {
    http.expectOne(url).flush({ ...sample, heapUsedMiB: { ...sample.heapUsedMiB, value: 48 }, heapMaxMiB: { status: 'NOT_AVAILABLE', value: null, unit: 'MIB' } });
    fixture.detectChanges();
    expect(pageText()).toContain('48 MiB');
    expect(pageText()).toContain('Falta el máximo del heap');
    expect(fixture.nativeElement.querySelector('[data-chart="heap"]')).toBeNull();
    button.click();
    http.expectOne(url).flush({ ...sample, observedAt: '2026-12-02T19:01:00Z', heapUsedMiB: { ...sample.heapUsedMiB, value: 140 }, heapMaxMiB: { ...sample.heapMaxMiB, value: 128 } });
    fixture.detectChanges();
    expect(pageText()).toContain('supera el máximo informado');
    expect(fixture.nativeElement.querySelector('[data-chart="heap"]')).toBeNull();
  });

  it('ignora una respuesta tardía sin reemplazar el último corte aceptado', () => {
    finishInitial();
    button.click();
    http.expectOne(url).flush({ ...sample, observedAt: '2026-12-02T18:59:00Z', heapUsedMiB: { ...sample.heapUsedMiB, value: 9 } });
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('time').dateTime).toBe(sample.observedAt);
    expect(pageText()).toContain('48 MiB');
    expect(pageText()).not.toContain('9 MiB');
    expect(fixture.nativeElement.querySelectorAll('[data-trend-point]')).toHaveLength(1);
  });
  it('marca antigüedad desde 120 segundos sin cambiar la frecuencia de consultas', () => {
    finishInitial();
    vi.advanceTimersByTime(60_000);
    http.expectOne(url).flush(sample);
    fixture.detectChanges();
    vi.advanceTimersByTime(54_000);
    fixture.detectChanges();
    expect(pageText()).toContain('Lectura reciente');
    expect(pageText()).toContain('antigüedad 119 s');
    http.expectNone(url);
    vi.advanceTimersByTime(1_000);
    fixture.detectChanges();
    expect(pageText()).toContain('Lectura antigua');
    expect(pageText()).toContain('antigüedad 120 s');
    http.expectNone(url);
  });

  it('registra solo cortes recibidos y muestra punto único sin tendencia inventada', () => {
    finishInitial();
    expect(fixture.nativeElement.querySelectorAll('[data-trend-point]')).toHaveLength(1);
    expect(pageText()).toContain('Un punto aislado no representa una tendencia');
    expect(fixture.nativeElement.querySelector('[data-observations] tbody tr')).not.toBeNull();
    vi.advanceTimersByTime(59_999);
    http.expectNone(url);
    vi.advanceTimersByTime(1);
    http.expectOne(url);
  });
});
