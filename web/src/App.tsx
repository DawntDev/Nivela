import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Activity,
  AlertCircle,
  Clock,
  Droplets,
  Moon,
  Printer,
  Radio,
  RefreshCw,
  SlidersHorizontal,
  Sun,
  Utensils,
  Zap,
} from 'lucide-react';
import type { ConnectionConfig, GlucosePoint, GlucoseUnit, TreatmentEvent } from './types';
import {
  computeAgp,
  computeStats,
  formatAge,
  formatDelta,
  formatGlucose,
  getGlucoseZone,
  getTrendMeta,
  getZoneColorVar,
  getZoneLabel,
} from './lib/glucose';
import { fetchFromJuggluco, generateDemoDataset } from './lib/juggluco';
import { GlucoseChart } from './components/GlucoseChart';
import { AgpChart } from './components/AgpChart';
import { ConnectionModal } from './components/ConnectionModal';

const STORAGE_KEY = 'nivela.config.v1';
const WINDOW_OPTIONS = [
  { label: '3 h', hours: 3 },
  { label: '6 h', hours: 6 },
  { label: '12 h', hours: 12 },
  { label: '24 h', hours: 24 },
  { label: '7 d', hours: 168 },
];

function loadInitialConfig(): { config: ConnectionConfig; unit: GlucoseUnit } {
  const isHttpsHosted =
    typeof window !== 'undefined' &&
    window.location.protocol === 'https:' &&
    window.location.hostname !== 'localhost';

  const fallback: ConnectionConfig = {
    mode: isHttpsHosted ? 'juggluco' : 'demo',
    baseUrl: isHttpsHosted
      ? `${window.location.origin}/juggluco`
      : 'http://127.0.0.1:17580',
    apiSecret: '',
    lowLimitMgdl: 70,
    highLimitMgdl: 180,
    refreshSeconds: 30,
  };

  let config = fallback;
  let unit: GlucoseUnit = 'mg/dL';

  try {
    const saved = localStorage.getItem(STORAGE_KEY);
    if (saved) {
      const parsed = JSON.parse(saved) as Partial<ConnectionConfig> & { unit?: GlucoseUnit };
      config = { ...fallback, ...parsed };
      if (parsed.unit === 'mmol/L' || parsed.unit === 'mg/dL') {
        unit = parsed.unit;
      }
    }
  } catch {
    // Ignore storage errors
  }

  // URL parameters allow sharing a direct live view link (?url=...&unit=mgdl)
  const params = new URLSearchParams(window.location.search);
  const urlParam = params.get('url');
  const secretParam = params.get('secret');
  const unitParam = params.get('unit');
  if (urlParam) {
    config = {
      ...config,
      mode: 'juggluco',
      baseUrl: urlParam,
      apiSecret: secretParam ?? config.apiSecret,
    };
  }
  if (unitParam === 'mmol') unit = 'mmol/L';
  if (unitParam === 'mgdl') unit = 'mg/dL';

  // Prevent HTTPS Mixed Content if a stale http:// URL was saved or passed
  if (isHttpsHosted && config.mode === 'juggluco' && config.baseUrl.startsWith('http://')) {
    config = {
      ...config,
      baseUrl: `${window.location.origin}/juggluco`,
    };
  }

  return { config, unit };
}

export function App() {
  const initial = useMemo(() => loadInitialConfig(), []);
  const [config, setConfig] = useState<ConnectionConfig>(initial.config);
  const [unit, setUnit] = useState<GlucoseUnit>(initial.unit);
  const [dark, setDark] = useState<boolean>(() =>
    window.matchMedia?.('(prefers-color-scheme: dark)').matches ?? false
  );
  const [windowHours, setWindowHours] = useState<number>(6);
  const [points, setPoints] = useState<GlucosePoint[]>([]);
  const [treatments, setTreatments] = useState<TreatmentEvent[]>([]);
  const [sensors, setSensors] = useState<string[]>([]);
  const [loading, setLoading] = useState<boolean>(false);
  const [error, setError] = useState<string | null>(null);
  const [lastSync, setLastSync] = useState<number>(Date.now());
  const [nowTick, setNowTick] = useState<number>(Date.now());
  const [modalOpen, setModalOpen] = useState<boolean>(false);

  useEffect(() => {
    document.documentElement.classList.toggle('dark', dark);
  }, [dark]);

  useEffect(() => {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify({ ...config, unit }));
    } catch {
      // Ignore storage errors
    }
  }, [config, unit]);

  const loadData = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      if (config.mode === 'demo') {
        const demo = generateDemoDataset();
        setPoints(demo.points);
        setTreatments(demo.treatments);
        setSensors(demo.sensors);
        setLastSync(demo.fetchedAt);
      } else {
        const res = await fetchFromJuggluco(config.baseUrl, config.apiSecret, windowHours);
        setPoints(res.points);
        setTreatments(res.treatments);
        setSensors(res.sensors);
        setLastSync(res.fetchedAt);
      }
    } catch (err) {
      const msg =
        err instanceof Error
          ? err.message
          : 'No se pudo conectar con el servidor web de Juggluco.';
      setError(msg);
    } finally {
      setLoading(false);
    }
  }, [config, windowHours]);

  useEffect(() => {
    void loadData();
  }, [loadData]);

  useEffect(() => {
    const id = window.setInterval(() => {
      setNowTick(Date.now());
    }, 15_000);
    return () => window.clearInterval(id);
  }, []);

  useEffect(() => {
    if (config.mode !== 'juggluco') return;
    const ms = Math.max(15, config.refreshSeconds) * 1000;
    const id = window.setInterval(() => {
      void loadData();
    }, ms);
    return () => window.clearInterval(id);
  }, [config.mode, config.refreshSeconds, loadData]);

  const latest = points.length > 0 ? points[points.length - 1] : null;
  const windowPoints = useMemo(() => {
    const cutoff =
      (latest ? Math.max(nowTick, latest.timestamp) : nowTick) -
      windowHours * 3600 * 1000;
    return points.filter((p) => p.timestamp >= cutoff);
  }, [points, latest, nowTick, windowHours]);

  const stats = useMemo(
    () => computeStats(windowPoints, config.lowLimitMgdl, config.highLimitMgdl),
    [windowPoints, config.lowLimitMgdl, config.highLimitMgdl]
  );

  const agp = useMemo(() => computeAgp(points), [points]);

  const latestZone = latest
    ? getGlucoseZone(latest.mgdl, config.lowLimitMgdl, config.highLimitMgdl)
    : 'in-range';
  const latestColor = getZoneColorVar(latestZone);
  const trendMeta = getTrendMeta(latest?.direction ?? 'NONE');

  return (
    <div className="min-h-screen pb-14">
      {/* Slim clinical top bar */}
      <header
        className="sticky top-0 z-30 border-b backdrop-blur-md"
        style={{
          backgroundColor: 'color-mix(in srgb, var(--surface) 88%, transparent)',
          borderColor: 'var(--border)',
        }}
      >
        <div className="mx-auto flex max-w-6xl items-center justify-between gap-3 px-4 py-3 sm:px-6">
          <div className="flex items-center gap-3">
            <div
              className="flex h-9 w-9 items-center justify-center rounded-xl font-extrabold text-white shadow-sm"
              style={{ backgroundColor: 'var(--accent)' }}
            >
              N
            </div>
            <div>
              <div className="flex items-center gap-2">
                <span className="text-base font-extrabold tracking-tight">Nivela</span>
                <span
                  className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] font-semibold"
                  style={{
                    backgroundColor:
                      config.mode === 'juggluco' ? 'var(--accent-soft)' : 'var(--surface-subtle)',
                    color: config.mode === 'juggluco' ? 'var(--accent)' : 'var(--muted)',
                  }}
                >
                  <span
                    className="h-1.5 w-1.5 rounded-full"
                    style={{
                      backgroundColor:
                        config.mode === 'juggluco' && !error ? 'var(--accent)' : 'var(--high)',
                    }}
                  />
                  {config.mode === 'juggluco' ? 'Juggluco en vivo' : 'Modo demo'}
                </span>
              </div>
              <p className="hidden text-[11px] sm:block" style={{ color: 'var(--muted)' }}>
                Monitor continuo multi-sensor · {sensors[0] ?? 'Sin sensor activo'}
              </p>
            </div>
          </div>

          <div className="no-print flex items-center gap-2">
            {/* Unit switch */}
            <div
              className="flex rounded-xl p-0.5 text-xs font-semibold"
              style={{ backgroundColor: 'var(--surface-subtle)' }}
            >
              {(['mg/dL', 'mmol/L'] as GlucoseUnit[]).map((u) => (
                <button
                  key={u}
                  type="button"
                  onClick={() => setUnit(u)}
                  className="rounded-lg px-2.5 py-1.5 transition"
                  style={{
                    backgroundColor: unit === u ? 'var(--surface)' : 'transparent',
                    color: unit === u ? 'var(--ink)' : 'var(--muted)',
                  }}
                >
                  {u}
                </button>
              ))}
            </div>

            <button
              type="button"
              onClick={() => void loadData()}
              className="rounded-xl border p-2 transition hover:opacity-80"
              style={{ borderColor: 'var(--border)', backgroundColor: 'var(--surface)' }}
              title="Actualizar ahora"
              aria-label="Actualizar ahora"
            >
              <RefreshCw className={`h-4 w-4 ${loading ? 'animate-spin' : ''}`} />
            </button>

            <button
              type="button"
              onClick={() => window.print()}
              className="hidden rounded-xl border p-2 transition hover:opacity-80 sm:inline-flex"
              style={{ borderColor: 'var(--border)', backgroundColor: 'var(--surface)' }}
              title="Imprimir reporte"
              aria-label="Imprimir reporte"
            >
              <Printer className="h-4 w-4" />
            </button>

            <button
              type="button"
              onClick={() => setDark((d) => !d)}
              className="rounded-xl border p-2 transition hover:opacity-80"
              style={{ borderColor: 'var(--border)', backgroundColor: 'var(--surface)' }}
              title={dark ? 'Modo día' : 'Modo noche'}
              aria-label={dark ? 'Modo día' : 'Modo noche'}
            >
              {dark ? <Sun className="h-4 w-4" /> : <Moon className="h-4 w-4" />}
            </button>

            <button
              type="button"
              onClick={() => setModalOpen(true)}
              className="flex items-center gap-1.5 rounded-xl px-3 py-2 text-xs font-semibold text-white transition hover:brightness-110"
              style={{ backgroundColor: 'var(--accent)' }}
            >
              <SlidersHorizontal className="h-3.5 w-3.5" />
              <span className="hidden sm:inline">Conexión</span>
            </button>
          </div>
        </div>
      </header>

      <main className="mx-auto mt-6 max-w-6xl space-y-5 px-4 sm:px-6">
        {/* Connected but waiting for first reading (e.g. sensor warmup) */}
        {!error && config.mode === 'juggluco' && points.length === 0 && (
          <div
            className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border px-4 py-3 text-sm"
            style={{
              backgroundColor: 'var(--accent-soft)',
              borderColor: 'color-mix(in srgb, var(--accent) 35%, var(--border))',
            }}
          >
            <div className="flex items-center gap-2.5">
              <Radio className="h-4 w-4 shrink-0 animate-pulse" style={{ color: 'var(--accent)' }} />
              <span>
                <strong>Conectado a Juggluco</strong> (
                <span className="font-mono-num">{config.baseUrl}</span>) — esperando la primera
                lectura del sensor. Si acabas de iniciarlo, aparecerá automáticamente al terminar el
                calentamiento.
              </span>
            </div>
            <button
              type="button"
              onClick={() => void loadData()}
              className="rounded-lg border px-2.5 py-1 text-xs font-semibold"
              style={{ borderColor: 'var(--border)', backgroundColor: 'var(--surface)' }}
            >
              Comprobar ahora
            </button>
          </div>
        )}

        {/* Connection error banner */}
        {error && (
          <div
            className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border px-4 py-3 text-sm"
            style={{
              backgroundColor: 'color-mix(in srgb, var(--low) 10%, var(--surface))',
              borderColor: 'color-mix(in srgb, var(--low) 35%, var(--border))',
            }}
          >
            <div className="flex items-center gap-2.5">
              <AlertCircle className="h-4 w-4 shrink-0" style={{ color: 'var(--low)' }} />
              <span>
                No se pudo leer <span className="font-mono-num">{config.baseUrl}</span>: {error}
              </span>
            </div>
            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={() => setModalOpen(true)}
                className="rounded-lg border px-2.5 py-1 text-xs font-semibold"
                style={{ borderColor: 'var(--border)', backgroundColor: 'var(--surface)' }}
              >
                Revisar URL
              </button>
              <button
                type="button"
                onClick={() => setConfig({ ...config, mode: 'demo' })}
                className="rounded-lg px-2.5 py-1 text-xs font-semibold text-white"
                style={{ backgroundColor: 'var(--accent)' }}
              >
                Volver a demo
              </button>
            </div>
          </div>
        )}

        {/* Primary Instrument Row */}
        <section className="grid grid-cols-1 gap-5 lg:grid-cols-12">
          {/* Live glucose readout */}
          <div
            className="relative overflow-hidden rounded-2xl border p-6 lg:col-span-5"
            style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)' }}
          >
            <div
              className="absolute inset-y-0 left-0 w-1.5"
              style={{ backgroundColor: latestColor }}
            />
            <div className="flex items-center justify-between text-xs" style={{ color: 'var(--muted)' }}>
              <span className="inline-flex items-center gap-1.5 font-semibold uppercase tracking-wider">
                <Droplets className="h-3.5 w-3.5" style={{ color: latestColor }} />
                Glucosa actual
              </span>
              <span className="font-mono-num inline-flex items-center gap-1">
                <Clock className="h-3.5 w-3.5" />
                {latest ? formatAge(latest.timestamp, nowTick) : 'sin datos'}
              </span>
            </div>

            <div className="mt-4 flex items-baseline gap-4">
              <div
                className="font-mono-num text-6xl font-bold leading-none tracking-tight sm:text-7xl"
                style={{ color: latestColor }}
              >
                {latest ? formatGlucose(latest.mgdl, unit) : '--'}
              </div>
              <div className="flex flex-col">
                <span className="text-3xl font-bold leading-none" style={{ color: latestColor }}>
                  {trendMeta.symbol}
                </span>
                <span className="mt-1 text-xs font-semibold" style={{ color: 'var(--muted)' }}>
                  {unit}
                </span>
              </div>
            </div>

            <div className="mt-5 flex flex-wrap items-center gap-2 text-xs">
              <span
                className="rounded-full px-2.5 py-1 font-semibold"
                style={{
                  backgroundColor: `color-mix(in srgb, ${latestColor} 14%, transparent)`,
                  color: latestColor,
                }}
              >
                {getZoneLabel(latestZone)} · {trendMeta.label}
              </span>
              <span
                className="font-mono-num rounded-full border px-2.5 py-1 font-medium"
                style={{ borderColor: 'var(--border)', color: 'var(--ink)' }}
              >
                Δ {formatDelta(latest?.deltaMgdl, unit)}
              </span>
              {latest?.sensor && (
                <span
                  className="inline-flex items-center gap-1 rounded-full border px-2.5 py-1"
                  style={{ borderColor: 'var(--border)', color: 'var(--muted)' }}
                >
                  <Radio className="h-3 w-3" />
                  {latest.sensor}
                </span>
              )}
            </div>
          </div>

          {/* Time-in-range & clinical metrics */}
          <div
            className="flex flex-col justify-between rounded-2xl border p-6 lg:col-span-7"
            style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)' }}
          >
            <div>
              <div className="flex items-center justify-between gap-2">
                <span
                  className="inline-flex items-center gap-1.5 text-xs font-semibold uppercase tracking-wider"
                  style={{ color: 'var(--muted)' }}
                >
                  <Activity className="h-3.5 w-3.5" style={{ color: 'var(--accent)' }} />
                  Tiempo en rango ({formatGlucose(config.lowLimitMgdl, unit)}–
                  {formatGlucose(config.highLimitMgdl, unit)} {unit})
                </span>
                <span className="font-mono-num text-xs" style={{ color: 'var(--muted)' }}>
                  Últimas {windowHours < 48 ? `${windowHours} h` : `${windowHours / 24} días`} ·{' '}
                  {stats.count} lecturas
                </span>
              </div>

              {/* Stacked horizontal TIR gauge */}
              <div className="mt-3 flex h-4 w-full overflow-hidden rounded-full bg-black/5">
                {[
                  { pct: stats.veryLowPct, color: 'var(--very-low)', title: 'Muy baja' },
                  { pct: stats.lowPct, color: 'var(--low)', title: 'Baja' },
                  { pct: stats.inRangePct, color: 'var(--accent)', title: 'En rango' },
                  { pct: stats.highPct, color: 'var(--high)', title: 'Alta' },
                  { pct: stats.veryHighPct, color: 'var(--very-high)', title: 'Muy alta' },
                ].map(
                  (seg) =>
                    seg.pct > 0 && (
                      <div
                        key={seg.title}
                        style={{ width: `${seg.pct}%`, backgroundColor: seg.color }}
                        title={`${seg.title}: ${seg.pct}%`}
                      />
                    )
                )}
              </div>

              <div className="mt-2.5 flex flex-wrap gap-x-4 gap-y-1 text-xs">
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full" style={{ backgroundColor: 'var(--low)' }} />
                  <span style={{ color: 'var(--muted)' }}>Bajo:</span>
                  <strong className="font-mono-num">
                    {(stats.lowPct + stats.veryLowPct).toFixed(1)}%
                  </strong>
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full" style={{ backgroundColor: 'var(--accent)' }} />
                  <span style={{ color: 'var(--muted)' }}>En rango:</span>
                  <strong className="font-mono-num" style={{ color: 'var(--accent)' }}>
                    {stats.inRangePct.toFixed(1)}%
                  </strong>
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full" style={{ backgroundColor: 'var(--high)' }} />
                  <span style={{ color: 'var(--muted)' }}>Alto:</span>
                  <strong className="font-mono-num">
                    {(stats.highPct + stats.veryHighPct).toFixed(1)}%
                  </strong>
                </span>
              </div>
            </div>

            {/* 4 crisp clinical KPIs */}
            <div className="mt-5 grid grid-cols-2 gap-3 sm:grid-cols-4">
              <div
                className="rounded-xl border px-3 py-2.5"
                style={{ borderColor: 'var(--border)', backgroundColor: 'var(--canvas)' }}
              >
                <div className="text-[11px] font-medium" style={{ color: 'var(--muted)' }}>
                  Promedio
                </div>
                <div className="font-mono-num mt-0.5 text-lg font-bold">
                  {stats.count ? formatGlucose(stats.averageMgdl, unit) : '--'}{' '}
                  <span className="text-[11px] font-normal" style={{ color: 'var(--muted)' }}>
                    {unit}
                  </span>
                </div>
              </div>

              <div
                className="rounded-xl border px-3 py-2.5"
                style={{ borderColor: 'var(--border)', backgroundColor: 'var(--canvas)' }}
              >
                <div className="text-[11px] font-medium" style={{ color: 'var(--muted)' }}>
                  GMI (HbA1c est.)
                </div>
                <div className="font-mono-num mt-0.5 text-lg font-bold">
                  {stats.count ? `${stats.gmiPercent.toFixed(1)}%` : '--'}
                </div>
              </div>

              <div
                className="rounded-xl border px-3 py-2.5"
                style={{ borderColor: 'var(--border)', backgroundColor: 'var(--canvas)' }}
              >
                <div className="text-[11px] font-medium" style={{ color: 'var(--muted)' }}>
                  Variabilidad (CV)
                </div>
                <div className="font-mono-num mt-0.5 text-lg font-bold">
                  {stats.count ? `${stats.cvPercent.toFixed(1)}%` : '--'}
                </div>
              </div>

              <div
                className="rounded-xl border px-3 py-2.5"
                style={{ borderColor: 'var(--border)', backgroundColor: 'var(--canvas)' }}
              >
                <div className="text-[11px] font-medium" style={{ color: 'var(--muted)' }}>
                  Mín / Máx
                </div>
                <div className="font-mono-num mt-0.5 text-lg font-bold">
                  {stats.count
                    ? `${formatGlucose(stats.minMgdl, unit)}–${formatGlucose(stats.maxMgdl, unit)}`
                    : '--'}
                </div>
              </div>
            </div>
          </div>
        </section>

        {/* Main Interactive Glucose Trajectory Chart */}
        <section
          className="rounded-2xl border p-5 sm:p-6"
          style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)' }}
        >
          <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
            <div>
              <h1 className="text-base font-bold tracking-tight">Tendencia de glucosa</h1>
              <p className="text-xs" style={{ color: 'var(--muted)' }}>
                Pasa el cursor o arrastra sobre la curva para inspeccionar cada lectura.
              </p>
            </div>
            <div
              className="no-print flex rounded-xl p-1 text-xs font-semibold"
              style={{ backgroundColor: 'var(--surface-subtle)' }}
            >
              {WINDOW_OPTIONS.map((opt) => (
                <button
                  key={opt.hours}
                  type="button"
                  onClick={() => setWindowHours(opt.hours)}
                  className="rounded-lg px-3 py-1.5 transition"
                  style={{
                    backgroundColor: windowHours === opt.hours ? 'var(--surface)' : 'transparent',
                    color: windowHours === opt.hours ? 'var(--ink)' : 'var(--muted)',
                  }}
                >
                  {opt.label}
                </button>
              ))}
            </div>
          </div>

          <GlucoseChart
            points={points}
            treatments={treatments}
            unit={unit}
            windowHours={windowHours}
            lowLimit={config.lowLimitMgdl}
            highLimit={config.highLimitMgdl}
          />
        </section>

        {/* Secondary Band: AGP 24h + Recent Treatments */}
        <section className="grid grid-cols-1 gap-5 lg:grid-cols-12">
          <div
            className="rounded-2xl border p-5 sm:p-6 lg:col-span-7"
            style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)' }}
          >
            <div className="mb-3 flex items-center justify-between gap-2">
              <div>
                <h2 className="text-base font-bold tracking-tight">Perfil ambulatorio (AGP 24 h)</h2>
                <p className="text-xs" style={{ color: 'var(--muted)' }}>
                  Mediana (P50) y bandas de percentiles P25–P75 y P10–P90 agrupadas por hora del día.
                </p>
              </div>
            </div>
            <AgpChart
              buckets={agp}
              unit={unit}
              lowLimit={config.lowLimitMgdl}
              highLimit={config.highLimitMgdl}
            />
          </div>

          <div
            className="rounded-2xl border p-5 sm:p-6 lg:col-span-5"
            style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)' }}
          >
            <div className="mb-3 flex items-center justify-between">
              <h2 className="text-base font-bold tracking-tight">Eventos recientes</h2>
              <span className="font-mono-num text-xs" style={{ color: 'var(--muted)' }}>
                {treatments.length} registrados
              </span>
            </div>

            {treatments.length === 0 ? (
              <p className="py-8 text-center text-xs" style={{ color: 'var(--muted)' }}>
                No hay comidas, insulina ni notas en este rango.
              </p>
            ) : (
              <ul className="divide-y" style={{ borderColor: 'var(--border)' }}>
                {treatments.slice(0, 6).map((t) => (
                  <li
                    key={t.id}
                    className="flex items-start justify-between gap-3 py-2.5 text-xs"
                    style={{ borderColor: 'var(--border)' }}
                  >
                    <div className="flex items-start gap-2.5">
                      <span
                        className="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-lg"
                        style={{ backgroundColor: 'var(--surface-subtle)', color: 'var(--accent)' }}
                      >
                        {t.carbs ? (
                          <Utensils className="h-3.5 w-3.5" />
                        ) : (
                          <Zap className="h-3.5 w-3.5" />
                        )}
                      </span>
                      <div>
                        <div className="font-semibold">
                          {t.eventType}
                          {t.carbs ? ` · ${t.carbs} g CH` : ''}
                          {t.insulin ? ` · ${t.insulin} U` : ''}
                          {t.duration ? ` · ${t.duration} min` : ''}
                        </div>
                        {t.notes && (
                          <div className="mt-0.5" style={{ color: 'var(--muted)' }}>
                            {t.notes}
                          </div>
                        )}
                      </div>
                    </div>
                    <span className="font-mono-num shrink-0" style={{ color: 'var(--muted)' }}>
                      {new Date(t.timestamp).toLocaleTimeString('es-MX', {
                        hour: '2-digit',
                        minute: '2-digit',
                        hour12: false,
                      })}
                    </span>
                  </li>
                ))}
              </ul>
            )}
          </div>
        </section>

        {/* Subtle footer */}
        <footer
          className="flex flex-wrap items-center justify-between gap-2 pt-2 text-[11px]"
          style={{ color: 'var(--muted)' }}
        >
          <span>
            Nivela · Interfaz abierta sobre Juggluco (multi-sensor) · Última actualización{' '}
            <span className="font-mono-num">
              {new Date(lastSync).toLocaleTimeString('es-MX', { hour12: false })}
            </span>
          </span>
          <span>Uso informativo; no sustituye indicaciones médicas.</span>
        </footer>
      </main>

      <ConnectionModal
        open={modalOpen}
        config={config}
        unit={unit}
        onClose={() => setModalOpen(false)}
        onSave={(next) => setConfig(next)}
      />
    </div>
  );
}

export default App;
