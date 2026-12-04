import { DOCUMENT } from '@angular/common';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import {
  ChangeDetectionStrategy, Component, DestroyRef, computed, effect, inject, signal, untracked,
} from '@angular/core';
import { Subscription, finalize } from 'rxjs';

import { crmSessionContextKey } from '../../core/auth/auth-session-context';
import { AuthSessionService } from '../../core/auth/auth-session.service';
import { RuntimeConfigService } from '../../core/config/runtime-config.service';
import {
  formatMetricValue, formatNumber, gaugeArc, heapUsage, metricLabel, readMetric, validSnapshot,
} from './platform-metrics.model';
import type { MetricKey, Reading, Snapshot, TrendKey } from './platform-metrics.model';
import {
  appendObservation, breakCoverage, buildSeries, createHistory, STALE_SECONDS,
} from './platform-metrics-history';
import type { MetricsHistory, SeriesPoint } from './platform-metrics-history';

const REFRESH_INTERVAL_MS = 60_000;
const DATE_FORMAT = new Intl.DateTimeFormat('es-PE', { dateStyle: 'short', timeStyle: 'medium' });
const TIME_FORMAT = new Intl.DateTimeFormat('es-PE', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
const PLOT_WIDTH = 620;
const PLOT_HEIGHT = 140;
const PLOT_LEFT = 72;
const PLOT_TOP = 22;

const TRENDS: ReadonlyArray<{ key: TrendKey; name: string }> = [
  { key: 'processCpuPercent', name: 'CPU del proceso Java' },
  { key: 'heapUsedMiB', name: 'Memoria heap usada' },
  { key: 'nonHeapUsedMiB', name: 'Memoria no heap' },
  { key: 'liveThreads', name: 'Hilos vivos de la JVM' },
  { key: 'collectionLatencyMs', name: 'Tiempo de lectura en el backend' },
];
const CARDS: ReadonlyArray<{ key: 'backend' | 'database' | 'uptimeSeconds'; name: string }> = [
  { key: 'backend', name: 'Backend' },
  { key: 'database', name: 'Base de datos' },
  { key: 'uptimeSeconds', name: 'Tiempo desde el arranque' },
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
  protected readonly history = signal<MetricsHistory>(createHistory());
  private readonly now = signal(Date.now());
  protected readonly selectedTrend = signal<TrendKey>('processCpuPercent');
  private readonly activePointId = signal<string | null>(null);
  private readonly tooltipOpen = signal(false);
  private request?: Subscription;

  protected readonly trendOptions = TRENDS;
  protected readonly stateCards = CARDS;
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
  protected readonly ageSeconds = computed(() => {
    const data = this.snapshot();
    return data ? Math.max(0, Math.floor((this.now() - Date.parse(data.observedAt)) / 1000)) : 0;
  });
  protected readonly isStale = computed(() => this.ageSeconds() >= STALE_SECONDS);
  protected readonly historyCount = computed(() => this.history().observations.length);
  protected readonly observationsNewest = computed(() => [...this.history().observations].reverse());
  protected readonly heap = computed(() => heapUsage(this.snapshot()));
  protected readonly heapTrack = computed(() => gaugeArc(100, 60, 60, 46, 'ring'));
  protected readonly heapFill = computed(() => {
    const data = this.heap();
    return data ? gaugeArc(data.percent, 60, 60, 46, 'ring') : null;
  });
  protected readonly cpuPercent = computed(() => {
    const reading = readMetric(this.snapshot(), 'processCpuPercent');
    return reading.status === 'valid' ? reading.value : null;
  });
  protected readonly cpuTrack = computed(() => gaugeArc(100, 60, 60, 46, 'half'));
  protected readonly cpuFill = computed(() => {
    const value = this.cpuPercent();
    return value === null ? null : gaugeArc(value, 60, 60, 46, 'half');
  });
  protected readonly nonHeapSeries = computed(() => buildSeries(this.history(), 'nonHeapUsedMiB', 180, 38));
  protected readonly threadSeries = computed(() => buildSeries(this.history(), 'liveThreads', 180, 38));
  protected readonly selectedSeries = computed(() =>
    buildSeries(this.history(), this.selectedTrend(), PLOT_WIDTH, PLOT_HEIGHT));
  protected readonly selectedMeta = computed(() =>
    this.trendOptions.find(item => item.key === this.selectedTrend())!);
  protected readonly hasCoverageBreak = computed(() =>
    this.selectedSeries().points.some(point => point.breakBefore));
  protected readonly plotPoints = computed(() => this.selectedSeries().points);
  protected readonly tooltipPoint = computed(() => {
    if (!this.tooltipOpen()) return null;
    const points = this.selectedSeries().points.filter(point => point.value !== null);
    return points.find(point => point.id === this.activePointId()) ?? points[0] ?? null;
  });

  constructor() {
    const onVisibilityChange = () => {
      this.visible.set(!this.document.hidden);
      if (this.document.hidden) {
        this.request?.unsubscribe();
        this.history.update(breakCoverage);
      }
    };
    this.document.addEventListener('visibilitychange', onVisibilityChange);
    inject(DestroyRef).onDestroy(() => this.document.removeEventListener('visibilitychange', onVisibilityChange));

    let previousSession: string | null = null;
    effect((cleanup) => {
      const activeSession = this.session();
      if (activeSession !== previousSession) {
        previousSession = activeSession;
        this.observation.set(null);
        this.history.set(createHistory());
        this.tooltipOpen.set(false);
        this.activePointId.set(null);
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
      const clock = setInterval(() => this.now.set(Date.now()), 1000);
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
          if (!validSnapshot(data)) {
            this.rememberFailure();
            return;
          }
          const currentHistory = this.history();
          const updatedHistory = appendObservation(currentHistory, data);
          if (updatedHistory !== currentHistory) {
            this.history.set(updatedHistory);
            this.observation.set({ session, data });
          }
          this.failure.set(null);
          this.now.set(Date.now());
        },
        error: (error: unknown) => {
          if (session !== this.session()) return;
          if (error instanceof HttpErrorResponse && [401, 403].includes(error.status)) {
            this.observation.set(null);
            this.history.set(createHistory());
            this.tooltipOpen.set(false);
            this.activePointId.set(null);
            this.failure.set('access');
            return;
          }
          this.rememberFailure();
        },
      });
  }

  protected value(key: MetricKey): string {
    return metricLabel(this.snapshot(), key);
  }

  protected exactValue(snapshot: Snapshot, key: TrendKey): string {
    return metricLabel(snapshot, key, true);
  }

  protected stateClass(key: 'backend' | 'database'): string {
    const reading = readMetric(this.snapshot(), key);
    return reading.status !== 'valid' ? 'unavailable' : reading.value === 'UP' ? 'up' : 'down';
  }

  protected trendValue(point: SeriesPoint): string {
    if (point.status === 'missing') return 'No disponible';
    if (point.status === 'invalid' || point.value === null) return 'Dato inválido';
    return formatMetricValue(this.selectedTrend(), point.value, true);
  }

  protected pointX(point: SeriesPoint): number {
    return PLOT_LEFT + point.x;
  }

  protected pointY(point: SeriesPoint): number {
    return PLOT_TOP + (point.y ?? PLOT_HEIGHT);
  }

  protected axisY(value: number): number {
    const maximum = this.selectedSeries().maximum;
    return PLOT_TOP + PLOT_HEIGHT * (1 - value / maximum);
  }

  protected axisLabel(value: number): string {
    return formatMetricValue(this.selectedTrend(), value, true);
  }

  protected timeLabel(point: SeriesPoint | undefined): string {
    return point ? TIME_FORMAT.format(new Date(point.timestamp)) : '';
  }

  protected linePath(points: readonly SeriesPoint[], mini = false): string {
    const x = (point: SeriesPoint) => mini ? point.x : this.pointX(point);
    const y = (point: SeriesPoint) => mini ? 5 + (point.y ?? 38) : this.pointY(point);
    return points.map((point, index) => (index === 0 ? 'M ' : ' L ') + x(point) + ' ' + y(point)).join('');
  }

  protected miniY(point: SeriesPoint): number {
    return 5 + (point.y ?? 38);
  }

  protected formatMiB(value: number): string {
    return formatMetricValue('heapUsedMiB', value);
  }

  protected percentLabel(value: number): string {
    return formatNumber(value) + ' %';
  }

  protected heapMessage(): string {
    const used = readMetric(this.snapshot(), 'heapUsedMiB');
    const maximum = readMetric(this.snapshot(), 'heapMaxMiB');
    if (used.status === 'missing') return 'El valor usado no está disponible; se omite la proporción.';
    if (used.status === 'invalid') return 'El valor usado no es válido; se omite la proporción.';
    if (maximum.status === 'missing') return 'Falta el máximo del heap; se conserva el valor usado y se omite el porcentaje.';
    if (maximum.status === 'invalid') return 'El máximo del heap no es válido; se conserva el valor usado y se omite la proporción.';
    if (maximum.value <= 0) return 'El máximo del heap debe ser positivo; se omite la proporción.';
    return 'El uso supera el máximo informado; se conservan los valores absolutos y se omite la proporción.';
  }
  protected onTrendSelection(event: Event): void {
    const key = (event.target as HTMLSelectElement).value;
    if (this.trendOptions.some(item => item.key === key)) {
      this.selectedTrend.set(key as TrendKey);
      this.activePointId.set(null);
      this.tooltipOpen.set(false);
    }
  }

  protected onTrendKeydown(event: KeyboardEvent): void {
    const points = this.selectedSeries().points.filter(point => point.value !== null);
    if (event.key === 'Escape') {
      this.tooltipOpen.set(false);
      return;
    }
    if (points.length === 0) return;
    const current = points.findIndex(point => point.id === this.activePointId());
    if (event.key === 'ArrowRight' || event.key === 'ArrowDown') {
      event.preventDefault();
      this.activePointId.set(points[Math.min(points.length - 1, current < 0 ? 0 : current + 1)]!.id);
    } else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') {
      event.preventDefault();
      this.activePointId.set(points[Math.max(0, current < 0 ? 0 : current - 1)]!.id);
    } else if (event.key === 'Home') {
      event.preventDefault();
      this.activePointId.set(points[0]!.id);
    } else if (event.key === 'End') {
      event.preventDefault();
      this.activePointId.set(points[points.length - 1]!.id);
    } else if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      if (current < 0) this.activePointId.set(points[0]!.id);
      this.tooltipOpen.set(true);
    }
  }

  protected openPoint(point: SeriesPoint): void {
    if (point.value === null) return;
    this.activePointId.set(point.id);
    this.tooltipOpen.set(true);
  }

  private rememberFailure(): void {
    this.now.set(Date.now());
    this.history.update(breakCoverage);
    this.failure.set('temporary');
  }
}
