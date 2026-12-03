import { DOCUMENT } from '@angular/common';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import {
  ChangeDetectionStrategy, Component, DestroyRef, computed, effect, inject, signal, untracked,
} from '@angular/core';
import { Subscription, finalize } from 'rxjs';

import { crmSessionContextKey } from '../../core/auth/auth-session-context';
import { AuthSessionService } from '../../core/auth/auth-session.service';
import { RuntimeConfigService } from '../../core/config/runtime-config.service';

type Unit = 'STATE' | 'SECONDS' | 'MIB' | 'PERCENT' | 'COUNT' | 'MILLISECONDS';
type Reading = {
  readonly status: 'AVAILABLE' | 'NOT_AVAILABLE';
  readonly value: number | 'UP' | 'DOWN' | null;
  readonly unit: Unit;
};
type MetricKey = 'backend' | 'database' | 'uptimeSeconds' | 'heapUsedMiB' | 'heapMaxMiB'
  | 'nonHeapUsedMiB' | 'processCpuPercent' | 'liveThreads' | 'poolMaxConnections'
  | 'collectionLatencyMs';
type Snapshot = Partial<Record<MetricKey, Reading>> & {
  readonly observedAt: string;
  readonly scope: 'SHARED_PLATFORM';
};

const REFRESH_INTERVAL_MS = 60_000;
const NUMBER_FORMAT = new Intl.NumberFormat('es-PE', { maximumFractionDigits: 2 });
const DATE_FORMAT = new Intl.DateTimeFormat('es-PE', { dateStyle: 'short', timeStyle: 'medium' });
const UNITS = { STATE: '', SECONDS: 's', MIB: 'MiB', PERCENT: '%', COUNT: '', MILLISECONDS: 'ms' } satisfies Record<Unit, string>;
const SECTIONS: ReadonlyArray<{ name: string; metrics: ReadonlyArray<{ key: MetricKey; name: string }> }> = [
  { name: 'Estado general', metrics: [
    { key: 'backend', name: 'Backend' },
    { key: 'database', name: 'Base de datos' },
    { key: 'uptimeSeconds', name: 'Tiempo activo del proceso' },
  ] },
  { name: 'Recursos', metrics: [
    { key: 'heapUsedMiB', name: 'Memoria heap usada' },
    { key: 'heapMaxMiB', name: 'Memoria heap máxima' },
    { key: 'nonHeapUsedMiB', name: 'Memoria no heap usada' },
  ] },
  { name: 'Rendimiento', metrics: [
    { key: 'processCpuPercent', name: 'CPU del proceso' },
    { key: 'liveThreads', name: 'Hilos activos de la JVM' },
    { key: 'collectionLatencyMs', name: 'Tiempo de lectura en el backend' },
  ] },
  { name: 'Conexiones', metrics: [
    { key: 'poolMaxConnections', name: 'Capacidad del pool JDBC' },
  ] },
];

@Component({
  selector: 'rf-platform-metrics-page',
  templateUrl: './platform-metrics.page.html',
  styleUrl: './platform-metrics.page.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PlatformMetricsPage {
  private readonly http = inject(HttpClient);
  private readonly config = inject(RuntimeConfigService);
  private readonly auth = inject(AuthSessionService);
  private readonly document = inject(DOCUMENT);
  private readonly visible = signal(!this.document.hidden);
  private readonly session = computed(() => {
    const user = this.auth.user();
    const actor = this.auth.isAuthenticated() && user?.role === 'ADMIN' ? crmSessionContextKey(user) : null;
    return actor === null ? null : JSON.stringify([this.auth.lifecycleVersion(), actor]);
  });
  private readonly observation = signal<{ session: string; data: Snapshot } | null>(null);
  private request?: Subscription;

  protected readonly sections = SECTIONS;
  protected readonly snapshot = computed(() => {
    const observation = this.observation();
    return observation && observation.session === this.session() ? observation.data : null;
  });
  protected readonly loading = signal(false);
  protected readonly failure = signal<'temporary' | 'access' | null>(null);
  protected readonly canRefresh = computed(() => this.visible() && this.session() !== null && this.failure() !== 'access');
  protected readonly observedAt = computed(() => {
    const data = this.snapshot();
    return data ? DATE_FORMAT.format(new Date(data.observedAt)) : '';
  });
  private readonly now = signal(Date.now());
  protected readonly ageSeconds = computed(() => {
    const data = this.snapshot();
    return data ? Math.max(0, Math.floor((this.now() - Date.parse(data.observedAt)) / 1000)) : 0;
  });
  protected readonly heap = computed(() => {
    const data = this.snapshot();
    const used = data?.heapUsedMiB;
    const max = data?.heapMaxMiB;
    return used?.status === 'AVAILABLE' && max?.status === 'AVAILABLE'
      && typeof used.value === 'number' && Number.isFinite(used.value) && used.value >= 0
      && typeof max.value === 'number' && Number.isFinite(max.value) && max.value > 0
      && used.value <= max.value ? { used: used.value, max: max.value } : null;
  });

  constructor() {
    const onVisibilityChange = () => {
      this.visible.set(!this.document.hidden);
      if (this.document.hidden) this.request?.unsubscribe();
    };
    this.document.addEventListener('visibilitychange', onVisibilityChange);
    inject(DestroyRef).onDestroy(() => this.document.removeEventListener('visibilitychange', onVisibilityChange));

    let previousSession: string | null = null;
    effect((cleanup) => {
      const activeSession = this.session();
      if (activeSession !== previousSession) {
        previousSession = activeSession;
        this.observation.set(null);
        this.failure.set(null);
      }
      if (!activeSession || !this.visible()) return;
      untracked(() => {
        this.now.set(Date.now());
        if (!this.snapshot() && this.failure() === null) this.refresh();
      });
      const update = setInterval(() => {
        if (this.failure() === null) this.refresh();
      }, REFRESH_INTERVAL_MS);
      const clock = setInterval(() => {
        if (this.failure() === 'temporary') this.now.set(Date.now());
      }, 1000);
      cleanup(() => {
        clearInterval(update);
        clearInterval(clock);
        this.request?.unsubscribe();
      });
    });
  }

  protected refresh(): void {
    const session = this.session();
    if (!session || this.document.hidden || this.loading() || this.failure() === 'access') return;
    this.loading.set(true);
    this.request = this.http.get<Snapshot>(this.config.apiUrl('/admin/metrics'), { timeout: 10_000 })
      .pipe(finalize(() => this.loading.set(false)))
      .subscribe({
        next: data => {
          if (session !== this.session()) return;
          if (data?.scope !== 'SHARED_PLATFORM' || !Number.isFinite(Date.parse(data.observedAt))) {
            this.rememberFailure();
            return;
          }
          this.observation.set({ session, data });
          this.failure.set(null);
        },
        error: (error: unknown) => {
          if (session !== this.session()) return;
          if (error instanceof HttpErrorResponse && [401, 403].includes(error.status)) {
            this.observation.set(null);
            this.failure.set('access');
            return;
          }
          this.rememberFailure();
        },
      });
  }

  protected display(reading: Reading | undefined): string {
    if (reading?.status !== 'AVAILABLE') return 'No disponible';
    if (reading.unit === 'STATE' && reading.value === 'UP') return 'Operativo';
    if (reading.unit === 'STATE' && reading.value === 'DOWN') return 'No operativo';
    if (typeof reading.value !== 'number' || !Number.isFinite(reading.value)) return 'No disponible';
    const unit = UNITS[reading.unit];
    return unit ? `${NUMBER_FORMAT.format(reading.value)} ${unit}` : NUMBER_FORMAT.format(reading.value);
  }

  private rememberFailure(): void {
    this.now.set(Date.now());
    this.failure.set('temporary');
  }
}
