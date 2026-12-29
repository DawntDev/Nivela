import { flushSync } from 'react-dom';
import { useCallback, useEffect, useMemo, useRef, useState, type CSSProperties } from 'react';
import type { ConnectionConfig, GlucoseUnit } from './types';
import { computeAgp, computeStats, formatGlucose, STANDARD } from './lib/glucose';
import { fetchFromJuggluco, generateDemoDataset, type FetchResult } from './lib/juggluco';
import {
  fetchNivelaFull,
  fetchNivelaRecent,
  mergeResults,
  NotNivelaError,
  subscribeNivela,
} from './lib/nivela';
import { GlucoseChart } from './components/GlucoseChart';
import { AgpChart } from './components/AgpChart';
import { AlertBar } from './components/AlertBar';
import { AlertsModal } from './components/AlertsModal';
import { Bedside } from './components/Bedside';
import { ConnectionModal } from './components/ConnectionModal';
import { Hero } from './components/Hero';
import { Roll } from './components/Roll';
import { prefersReducedMotion } from './lib/motion';
import { useAlerts } from './lib/useAlerts';

const STORAGE_KEY = 'nivela.config.v1';
const THEME_KEY = 'nivela.theme';
const DARK_QUERY = '(prefers-color-scheme: dark)';
const STALE_MS = 15 * 60_000;
const EMPTY: FetchResult = { points: [], treatments: [], sensors: [], fetchedAt: 0 };

function readTheme(): string | null {
  try {
    return localStorage.getItem(THEME_KEY);
  } catch {
    return null;
  }
}

function loadInitialConfig(): { config: ConnectionConfig; unit: GlucoseUnit } {
  const { origin, protocol, hostname, search } = window.location;
  const isHttpsHosted = protocol === 'https:' && hostname !== 'localhost';

  const fallback: ConnectionConfig = {
    mode: isHttpsHosted ? 'nivela' : 'demo',
    baseUrl: isHttpsHosted ? origin : 'http://127.0.0.1:8080',
    apiSecret: '',
    refreshSeconds: 30,
  };

  let config = fallback;
  let unit: GlucoseUnit = 'mg/dL';
  try {
    const saved = localStorage.getItem(STORAGE_KEY);
    if (saved) {
      const { unit: savedUnit, ...rest } = JSON.parse(saved) as Partial<ConnectionConfig> & {
        unit?: GlucoseUnit;
      };
      config = { ...fallback, ...rest };
      if (savedUnit === 'mmol/L') unit = savedUnit;
    }
  } catch {
    // Configuración dañada: se usan los valores por defecto
  }

  // Antes la web hospedada leía a través de /juggluco; ahora habla con el servidor Nivela.
  if (
    isHttpsHosted &&
    config.mode === 'juggluco' &&
    (config.baseUrl === `${origin}/juggluco` || config.baseUrl === origin)
  ) {
    config = { ...config, mode: 'nivela', baseUrl: origin };
  }

  // Enlaces directos: ?token=… (Nivela) o ?url=…&secret=… (Juggluco)
  const params = new URLSearchParams(search);
  const token = params.get('token');
  const url = params.get('url');
  if (token) {
    config = { ...config, mode: 'nivela', baseUrl: origin, apiSecret: '', shareToken: token };
  } else if (url) {
    config = {
      ...config,
      mode: 'juggluco',
      baseUrl: url,
      apiSecret: params.get('secret') ?? config.apiSecret,
    };
  }
  if (params.get('unit') === 'mmol') unit = 'mmol/L';
  if (params.get('unit') === 'mgdl') unit = 'mg/dL';

  // El navegador bloquea http:// dentro de una página https://
  if (isHttpsHosted && config.mode !== 'demo' && config.baseUrl.startsWith('http://')) {
    config = { ...config, mode: 'nivela', baseUrl: origin };
  }
  return { config, unit };
}

const isFromShareLink = () => new URLSearchParams(window.location.search).has('token');

export function App() {
  const initial = useMemo(() => loadInitialConfig(), []);
  const [config, setConfig] = useState<ConnectionConfig>(initial.config);
  const [unit, setUnit] = useState<GlucoseUnit>(initial.unit);
  const [dark, setDark] = useState(() => document.documentElement.classList.contains('dark'));
  const [windowHours, setWindowHours] = useState(6);
  /** Fin de la vista cuando se mira el pasado; null = sigue al momento actual. */
  const [viewEnd, setViewEnd] = useState<number | null>(null);
  const [data, setData] = useState<FetchResult>(EMPTY);
  const [error, setError] = useState<string | null>(null);
  const [live, setLive] = useState(false);
  const [now, setNow] = useState(Date.now());
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [alertsOpen, setAlertsOpen] = useState(false);
  const [bedsideOpen, setBedsideOpen] = useState(false);
  /** Cambia con cada conexión para descartar respuestas de la anterior. */
  const session = useRef(0);

  useEffect(() => {
    document.documentElement.classList.toggle('dark', dark);
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute('content', dark ? '#0a1238' : '#1f3bff');
  }, [dark]);

  // Sin elección propia, el tema sigue al sistema aunque cambie con la página abierta
  useEffect(() => {
    const mq = window.matchMedia(DARK_QUERY);
    const sync = () => {
      const saved = readTheme();
      setDark(saved ? saved === 'dark' : mq.matches);
    };
    mq.addEventListener('change', sync);
    window.addEventListener('storage', sync);
    return () => {
      mq.removeEventListener('change', sync);
      window.removeEventListener('storage', sync);
    };
  }, []);

  const toggleTheme = () => {
    // Fundido entre temas; la clase se cambia aquí para que la captura ya la incluya
    const apply = () => {
      document.documentElement.classList.toggle('dark', !dark);
      flushSync(() => setDark(!dark));
    };
    if ('startViewTransition' in document && !prefersReducedMotion()) document.startViewTransition(apply);
    else apply();
    try {
      // Si vuelve a coincidir con el sistema, se olvida la elección para seguirlo otra vez
      if (!dark === window.matchMedia(DARK_QUERY).matches) localStorage.removeItem(THEME_KEY);
      else localStorage.setItem(THEME_KEY, dark ? 'light' : 'dark');
    } catch {
      // Sin almacenamiento: el tema dura lo que la pestaña
    }
  };

  // La pantalla completa va antes que el diálogo: lo último en entrar queda encima. Si tarda o no
  // existe (iPhone), el modo mesita llena la ventana igual.
  const openBedside = async () => {
    const full = document.documentElement.requestFullscreen?.({ navigationUI: 'hide' }).catch(() => undefined);
    await Promise.race([full, new Promise((r) => setTimeout(r, 1000))]);
    setBedsideOpen(true);
  };

  useEffect(() => {
    if (isFromShareLink()) return; // un enlace ajeno no debe pisar la configuración propia
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify({ ...config, unit }));
    } catch {
      // Sin almacenamiento
    }
  }, [config, unit]);

  const load = useCallback(
    async (full: boolean) => {
      const id = session.current;
      try {
        let next: FetchResult;
        let merge = false;
        if (config.mode === 'demo') {
          next = generateDemoDataset();
        } else if (config.mode === 'juggluco') {
          next = await fetchFromJuggluco(config.baseUrl, config.apiSecret, 168);
        } else {
          try {
            next = full ? await fetchNivelaFull(config) : await fetchNivelaRecent(config);
            merge = !full;
          } catch (err) {
            // Despliegue anterior sin back/: el proxy /juggluco del mismo dominio aún sirve
            if (!(err instanceof NotNivelaError) || config.baseUrl !== window.location.origin) throw err;
            next = await fetchFromJuggluco(`${config.baseUrl}/juggluco`, config.apiSecret, 168);
          }
        }
        if (id !== session.current) return;
        setData((prev) => {
          if (config.mode !== 'nivela' || !prev.fetchedAt) return next;
          // Una carga completa que tarda no debe borrar lecturas llegadas mientras tanto
          const merged = mergeResults(prev, next);
          return merge ? merged : { ...merged, treatments: next.treatments };
        });
        setError(null);
        setNow(Date.now());
      } catch (err) {
        if (id !== session.current) return;
        setError(
          err instanceof TypeError || !(err instanceof Error)
            ? 'No hay respuesta. Revisa que el servidor esté encendido y en la misma red.'
            : err.message
        );
      }
    },
    [config]
  );

  // Conexión nueva: carga completa + avisos en tiempo real
  useEffect(() => {
    session.current += 1;
    setData(EMPTY);
    setError(null);
    setLive(false);
    void load(true);
    if (config.mode !== 'nivela') return;
    return subscribeNivela(
      config,
      (kind) => void load(kind !== 'entries'),
      setLive,
      () => void load(true)
    );
  }, [config, load]);

  // Respaldo por si el tiempo real se corta (y única vía con Juggluco)
  useEffect(() => {
    if (config.mode === 'demo') return;
    const seconds = live ? 120 : Math.max(15, config.refreshSeconds);
    const id = window.setInterval(() => void load(false), seconds * 1000);
    return () => window.clearInterval(id);
  }, [config.mode, config.refreshSeconds, live, load]);

  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), 15_000);
    const onVisible = () => {
      if (document.visibilityState !== 'visible') return;
      setNow(Date.now());
      if (config.mode !== 'demo') void load(false);
    };
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      window.clearInterval(id);
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [config.mode, load]);

  const { points, treatments, sensors } = data;
  const { low, high } = STANDARD;
  const latest = points.length > 0 ? points[points.length - 1] : null;
  const { apiSecret, shareToken } = config;
  const hosted = config.mode === 'nivela' && config.baseUrl.replace(/\/+$/, '') === window.location.origin;
  const server = useMemo(() => (hosted ? { apiSecret, shareToken } : null), [hosted, apiSecret, shareToken]);
  const alerts = useAlerts({ latest, now, unit, demo: config.mode === 'demo', server });
  const present = Math.max(now, latest?.timestamp ?? 0);
  const to = viewEnd ?? present;
  const from = to - windowHours * 3600_000;
  const windowPoints = useMemo(
    () => points.filter((p) => p.timestamp >= from && p.timestamp <= to),
    [points, from, to]
  );
  const move = (direction: -1 | 1) => {
    const next = to + direction * windowHours * 1800_000; // media ventana, para no perder el hilo
    setViewEnd(next >= present ? null : next);
  };
  const stats = useMemo(() => computeStats(windowPoints, low, high), [windowPoints, low, high]);
  const agp = useMemo(() => computeAgp(points), [points]);

  const isLive = live && config.mode !== 'demo' && !error;
  const activeSensor = sensors[0] ?? latest?.sensor;
  const isStale = Boolean(latest && now - latest.timestamp > STALE_MS);
  const status =
    config.mode === 'demo'
      ? 'Datos de demostración'
      : error
        ? 'Sin conexión'
        : isStale
          ? ''
          : isLive && !latest
            ? 'Esperando lecturas'
            : isLive
              ? ''
              : activeSensor
                ? `Sensor ${activeSensor}`
                : '';
  const pct = (v: number) => `${Math.round(v)} %`;
  const zones = [
    { name: 'Muy alta', pct: stats.veryHighPct, color: 'var(--very-high)' },
    { name: 'Alta', pct: stats.highPct, color: 'var(--high)' },
    { name: 'En rango', pct: stats.inRangePct, color: 'var(--in-range)' },
    { name: 'Baja', pct: stats.lowPct, color: 'var(--low)' },
    { name: 'Muy baja', pct: stats.veryLowPct, color: 'var(--very-low)' },
  ];

  // Porcentajes enteros que siempre suman 100: lo que sobra al redondear hacia abajo se
  // reparte entre las zonas con el decimal más alto
  const whole = zones.map((z) => Math.floor(z.pct));
  if (stats.count) {
    zones
      .map((z, i) => ({ i, rest: z.pct - whole[i] }))
      .sort((a, b) => b.rest - a.rest)
      .slice(0, 100 - whole.reduce((a, b) => a + b, 0))
      .forEach(({ i }) => whole[i]++);
  }

  // Barra de tiempo en rango: cada zona ocupa de start a end, con un hueco entre vecinas.
  // Una zona con algo de tiempo siempre se ve, aunque sea menos del 1.5 %.
  const widths = zones.map((z) => (z.pct > 0 ? Math.max(1.5, z.pct) : 0));
  const total = widths.reduce((a, b) => a + b, 0) || 1;
  const shares = zones.map((z, i) => {
    const start = (widths.slice(i + 1).reduce((a, b) => a + b, 0) / total) * 100;
    const end = start + (widths[i] / total) * 100;
    return { ...z, whole: whole[i], start, end: widths[i] ? Math.max(start, end - (end < 99.9 ? 0.6 : 0)) : start };
  });

  return (
    <div className="min-h-screen">
      <Hero
        latest={latest}
        now={now}
        unit={unit}
        low={low}
        high={high}
        dark={dark}
        live={isLive}
        sensor={activeSensor}
        status={status}
        onUnit={setUnit}
        onToggleTheme={toggleTheme}
        onOpenSettings={() => setSettingsOpen(true)}
        alertsOn={alerts.settings.on}
        onOpenAlerts={() => setAlertsOpen(true)}
      >
        <GlucoseChart
          points={points}
          treatments={treatments}
          unit={unit}
          low={low}
          high={high}
          hours={windowHours}
          from={from}
          to={to}
          now={now}
          atNow={viewEnd === null}
          onHours={setWindowHours}
          onMove={move}
          onNow={() => setViewEnd(null)}
        />
      </Hero>

      <main className="gutter mx-auto max-w-6xl pt-8 sm:pt-12 2xl:max-w-7xl">
        {error && (
          <div
            role="alert"
            className="mb-8 flex flex-wrap items-center justify-between gap-4 rounded-[28px] p-[24px] text-[1.0625rem]"
            style={{ backgroundColor: 'var(--surface)' }}
          >
            <p className="min-w-0 max-w-xl">
              <strong className="font-semibold [overflow-wrap:anywhere]">No se pudo leer {config.baseUrl}.</strong> {error}
            </p>
            <div className="flex flex-wrap gap-3">
              <button type="button" onClick={() => void load(true)} className="btn-primary">
                Reintentar
              </button>
              <button type="button" onClick={() => setSettingsOpen(true)} className="btn-quiet">
                Revisar conexión
              </button>
            </div>
          </div>
        )}

        <section>
          <h2 className="sr-only">Resumen del periodo que muestra la gráfica</h2>
          <div className="grid gap-5 lg:grid-cols-5">
            <div className="rise block-invert flex flex-col justify-between gap-8 rounded-[28px] p-[24px] sm:rounded-[36px] sm:p-[40px] lg:col-span-3">
              <div className="flex flex-wrap items-end justify-between gap-x-8 gap-y-4">
                <div>
                  <div className="font-display text-[min(clamp(5.5rem,3.5rem+6vw,9rem),24vw)] font-bold leading-[0.8] tracking-[-0.04em]">
                    {stats.count ? <Roll value={pct(whole[2])} /> : <span className="text-5xl">Sin datos</span>}
                  </div>
                  <p className="mt-5 text-xl">
                    en rango, entre {formatGlucose(low, unit)} y {formatGlucose(high, unit)} {unit},{' '}
                    {viewEnd !== null
                      ? 'en el periodo que estás viendo'
                      : windowHours === 168
                        ? 'en los últimos 7 días'
                        : `en las últimas ${windowHours} horas`}
                  </p>
                </div>
              </div>
              <div>
                <div className="relative h-5 overflow-hidden rounded-full" aria-hidden="true">
                  {shares.map((z) => (
                    <div
                      key={z.name}
                      className="share-clip absolute inset-0"
                      style={{ backgroundColor: z.color, clipPath: `inset(0 ${100 - z.end}% 0 ${z.start}%)` }}
                    />
                  ))}
                </div>
                <ul className="mt-5 flex flex-col gap-x-6 gap-y-2 text-base sm:flex-row sm:flex-wrap">
                  {[...shares].reverse().map((z) => (
                    <li key={z.name} className="flex items-center gap-2">
                      <span className="h-3 w-3 rounded-full" style={{ backgroundColor: z.color }} />
                      {z.name} <strong className="tnum ml-auto whitespace-nowrap font-semibold sm:ml-0">{stats.count ? pct(z.whole) : '--'}</strong>
                    </li>
                  ))}
                </ul>
              </div>
            </div>

            <dl className="rise grid grid-cols-[repeat(auto-fit,minmax(min(100%,max(8rem,calc(50%-1.25rem))),1fr))] gap-3 sm:gap-5 lg:col-span-2" style={{ '--delay': '50ms' } as CSSProperties}>
              <Metric name="Promedio" value={stats.count ? formatGlucose(stats.averageMgdl, unit) : '--'} note={unit} />
              <Metric
                name="GMI"
                value={stats.count ? `${stats.gmiPercent.toFixed(1)} %` : '--'}
                note="HbA1c estimada"
              />
              <Metric
                name="Variabilidad"
                value={stats.count ? pct(stats.cvPercent) : '--'}
                note="CV"
              />
              <Metric
                name="Mínima y máxima"
                value={
                  stats.count ? `${formatGlucose(stats.minMgdl, unit)}–${formatGlucose(stats.maxMgdl, unit)}` : '--'
                }
                note={unit}
              />
            </dl>
          </div>
        </section>

        <section className="mt-14 grid gap-5 lg:grid-cols-5">
          <div className="rise panel p-[24px] sm:p-[32px] lg:col-span-3" style={{ '--delay': '90ms' } as CSSProperties}>
            <h2 className="font-display text-2xl font-semibold tracking-tight sm:text-3xl">Tu patrón de 24 horas</h2>
            <p className="mb-6 mt-2 text-base" style={{ color: 'var(--muted)' }}>
              Tus últimos 7 días, hora por hora. La línea es lo habitual (la mediana); la franja de adentro reúne la mitad de tus lecturas y la de afuera, 8 de cada 10.
            </p>
            <AgpChart points={points} now={now} buckets={agp} unit={unit} lowLimit={low} highLimit={high} />
          </div>

          <div className="rise panel p-[24px] sm:p-[32px] lg:col-span-2" style={{ '--delay': '120ms' } as CSSProperties}>
            <h2 className="font-display text-2xl font-semibold tracking-tight sm:text-3xl">Eventos</h2>
            {treatments.length === 0 ? (
              <p className="mt-4 text-base" style={{ color: 'var(--muted)' }}>
                Aún no hay comidas, insulina ni notas en los últimos 7 días.
              </p>
            ) : (
              <ul className="mt-5 space-y-5">
                {treatments.slice(0, 6).map((t) => (
                  <li key={t.id} className="flex gap-3.5">
                    <span
                      aria-hidden="true"
                      className="mt-1.5 h-3 w-3 shrink-0 rounded-full"
                      style={{
                        backgroundColor: t.carbs ? 'var(--carbs)' : t.insulin ? 'var(--insulin)' : 'var(--muted)',
                      }}
                    />
                    <div className="min-w-0 flex-1">
                      <div className="flex flex-wrap justify-between gap-x-3">
                        <span className="text-[1.0625rem] font-semibold">{t.eventType}</span>
                        <time className="tnum shrink-0 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                          {eventTime(t.timestamp)}
                        </time>
                      </div>
                      <p className="text-base" style={{ color: 'var(--muted)' }}>
                        {[
                          t.carbs && `${t.carbs} g de carbohidratos`,
                          t.insulin && `${t.insulin} U de insulina`,
                          t.duration && `${t.duration} min`,
                        ]
                          .filter(Boolean)
                          .join(', ')}
                        {t.notes && <span className="block">{t.notes}</span>}
                      </p>
                    </div>
                  </li>
                ))}
              </ul>
            )}
          </div>
        </section>

      </main>

      <footer
        className="gutter safe-bottom mx-auto mt-12 max-w-6xl text-[0.9375rem] 2xl:max-w-7xl"
        style={{ color: 'var(--muted)' }}
      >
        Nivela es código abierto (GPLv3), basado en Juggluco. Es informativo y no sustituye el consejo de tu equipo
        médico.
      </footer>

      <AlertBar alerts={alerts} />
      {alertsOpen && (
        <AlertsModal
          alerts={alerts}
          unit={unit}
          demo={config.mode === 'demo'}
          onClose={() => setAlertsOpen(false)}
          onBedside={() => void openBedside()}
        />
      )}
      {bedsideOpen && (
        <Bedside
          latest={latest}
          now={now}
          unit={unit}
          alerts={alerts}
          demo={config.mode === 'demo'}
          offline={Boolean(error)}
          onClose={() => setBedsideOpen(false)}
        />
      )}
      {settingsOpen && (
        <ConnectionModal
          config={config}
          unit={unit}
          onClose={() => setSettingsOpen(false)}
          onSave={setConfig}
        />
      )}
    </div>
  );
}

function Metric(props: { name: string; value: string; note: string }) {
  return (
    <div className="panel flex flex-col justify-between gap-4 p-[16px] sm:p-[24px]">
      <dt className="text-base font-medium">{props.name}</dt>
      <dd>
        <span className="font-display tnum block whitespace-nowrap text-[clamp(1.4rem,0.75rem+3.2vw,1.875rem)] font-semibold tracking-tight sm:text-[min(2.25rem,6vw)] lg:text-[min(1.875rem,3vw)] xl:text-[min(2.25rem,3.4vw)]">
          <Roll value={props.value} />
        </span>
        <span className="mt-1 block text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
          {props.note}
        </span>
      </dd>
    </div>
  );
}

function eventTime(ts: number): string {
  const d = new Date(ts);
  const time = d.toLocaleTimeString('es-MX', { hour: '2-digit', minute: '2-digit', hour12: false });
  if (d.toDateString() === new Date().toDateString()) return time;
  return `${d.toLocaleDateString('es-MX', { weekday: 'short' })} ${time}`;
}
