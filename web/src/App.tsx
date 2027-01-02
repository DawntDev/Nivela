import { FileText } from 'lucide-react';
import { flushSync } from 'react-dom';
import { useCallback, useEffect, useMemo, useRef, useState, type CSSProperties } from 'react';
import type { ConnectionConfig, GlucoseUnit, TreatmentEvent } from './types';
import { computeAgp, computeStats, formatGlucose, STANDARD } from './lib/glucose';
import { fetchFromJuggluco, generateDemoDataset, type FetchResult } from './lib/juggluco';
import {
  deleteEvent,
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
import { EventForm } from './components/EventForm';
import { EventList } from './components/EventList';
import { Hero } from './components/Hero';
import { RangeBar, rangeShares } from './components/RangeBar';
import { Report } from './components/Report';
import { Roll } from './components/Roll';
import { SplashScreen } from './components/SplashScreen';
import { prefersReducedMotion } from './lib/motion';
import { useAlerts } from './lib/useAlerts';
import { useReportRoute } from './lib/useReportRoute';

const STORAGE_KEY = 'nivela.config.v1';
const THEME_KEY = 'nivela.theme';
const HOURS_KEY = 'nivela.hours';
const VALID_HOURS = [3, 6, 12, 24, 168] as const;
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

function readHours(): number {
  try {
    const saved = Number(localStorage.getItem(HOURS_KEY));
    if ((VALID_HOURS as readonly number[]).includes(saved)) return saved;
  } catch {
    // Sin almacenamiento: se usa el valor por defecto
  }
  return 6;
}

/** La dirección viene de web/.env al compilar. Sin ella, la web compilada lee del servidor que la sirve; en desarrollo, demo. */
function serverUrl(): string {
  const { origin, protocol } = window.location;
  // El navegador bloquea http:// dentro de una página https://
  const blocked = protocol === 'https:' && __NIVELA_URL__.startsWith('http://');
  if (__NIVELA_URL__ && !blocked) return __NIVELA_URL__;
  return import.meta.env.PROD ? origin : '';
}

function loadInitialConfig(): { config: ConnectionConfig; unit: GlucoseUnit } {
  const baseUrl = serverUrl();
  let config: ConnectionConfig = { mode: baseUrl ? 'nivela' : 'demo', baseUrl, apiSecret: '', refreshSeconds: 30 };
  let unit: GlucoseUnit = 'mg/dL';
  try {
    const saved = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? '{}') as Partial<ConnectionConfig> & {
      unit?: GlucoseUnit;
    };
    // El secreto guardado para otra dirección no se le manda a esta
    if (saved.apiSecret && saved.baseUrl === baseUrl) config = { ...config, apiSecret: saved.apiSecret };
    if (saved.unit === 'mmol/L') unit = saved.unit;
  } catch {
    // Configuración dañada: se usan los valores por defecto
  }

  const params = new URLSearchParams(window.location.search);
  const token = params.get('token');
  if (token && baseUrl) config = { ...config, apiSecret: '', shareToken: token };
  if (params.get('unit') === 'mmol') unit = 'mmol/L';
  if (params.get('unit') === 'mgdl') unit = 'mg/dL';
  return { config, unit };
}

const isFromShareLink = () => new URLSearchParams(window.location.search).has('token');

export function App() {
  const initial = useMemo(() => loadInitialConfig(), []);
  const [config, setConfig] = useState<ConnectionConfig>(initial.config);
  const [unit, setUnit] = useState<GlucoseUnit>(initial.unit);
  const [dark, setDark] = useState(() => document.documentElement.classList.contains('dark'));
  const [windowHours, setWindowHours] = useState<number>(readHours);
  /** Fin de la vista cuando se mira el pasado; null = sigue al momento actual. */
  const [viewEnd, setViewEnd] = useState<number | null>(null);
  const [data, setData] = useState<FetchResult>(EMPTY);
  const [error, setError] = useState<string | null>(null);
  const [live, setLive] = useState(false);
  const [now, setNow] = useState(Date.now());
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [alertsOpen, setAlertsOpen] = useState(false);
  const report = useReportRoute();
  /** El formulario: uno nuevo, o el registro que se corrige. */
  const [eventOpen, setEventOpen] = useState<'new' | TreatmentEvent | null>(null);
  const [bedsideOpen, setBedsideOpen] = useState(false);
  const [splashOpen, setSplashOpen] = useState(true);
  /** Cambia con cada conexión para descartar respuestas de la anterior. */
  const session = useRef(0);

  useEffect(() => {
    const root = document.documentElement;
    root.classList.add('theme-swap');
    root.classList.toggle('dark', dark);
    void root.offsetHeight; // aplica los colores del tema antes de volver a permitir la transición
    root.classList.remove('theme-swap');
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
    try {
      localStorage.setItem(HOURS_KEY, String(windowHours));
    } catch {
      // Sin almacenamiento
    }
  }, [windowHours]);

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

  // Respaldo por si el tiempo real se corta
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
  /** Un enlace compartido es solo para mirar; sin secreto, el formulario lo pide. */
  const canRecord = config.mode === 'nivela' && !shareToken && data.readOnly !== undefined;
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
  const shares = useMemo(() => rangeShares(stats), [stats]);

  return (
    <div className="min-h-screen">
      {report.open ? (
        <Report config={config} unit={unit} points={points} treatments={treatments} now={now} onClose={report.hide} />
      ) : (
      <>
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
        onOpenReport={report.show}
        onBedside={() => void openBedside()}
        onRecord={canRecord ? () => setEventOpen('new') : undefined}
      >
        <GlucoseChart
          points={points}
          treatments={treatments}
          forecast={data.forecast}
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
            <button type="button" onClick={() => void load(true)} className="btn-primary">
              Reintentar
            </button>
          </div>
        )}

        <section>
          <h2 className="sr-only">Resumen del periodo que muestra la gráfica</h2>
          <div className="grid gap-5 lg:grid-cols-5">
            <div className="rise block-invert flex flex-col justify-between gap-8 rounded-[28px] p-[24px] sm:rounded-[36px] sm:p-[40px] lg:col-span-3">
              <div className="flex flex-wrap items-end justify-between gap-x-8 gap-y-4">
                <div>
                  <div className="font-display text-[min(clamp(5.5rem,3.5rem+6vw,9rem),24vw)] font-bold leading-[0.8] tracking-[-0.04em]">
                    {stats.count ? <Roll value={pct(shares[2].whole)} /> : <span className="text-5xl">Sin datos</span>}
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
              <RangeBar shares={shares} empty={!stats.count} />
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
            <button type="button" onClick={report.show} className="btn-quiet no-print mt-6 flex items-center gap-2 text-left">
              <FileText aria-hidden="true" className="h-5 w-5 shrink-0" />
              Ver el reporte de tus últimos días
            </button>
          </div>

          <div className="rise panel p-[24px] sm:p-[32px] lg:col-span-2" style={{ '--delay': '120ms' } as CSSProperties}>
            <EventList
              events={treatments}
              unit={unit}
              onAdd={canRecord ? () => setEventOpen('new') : undefined}
              onEdit={canRecord && !data.readOnly ? setEventOpen : undefined}
              onDelete={
                canRecord && !data.readOnly
                  ? async (id) => {
                      await deleteEvent(config, id);
                      await load(true);
                    }
                  : undefined
              }
            />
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
      </>
      )}

      <AlertBar alerts={alerts} />
      {alertsOpen && (
        <AlertsModal
          alerts={alerts}
          unit={unit}
          demo={config.mode === 'demo'}
          onClose={() => setAlertsOpen(false)}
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
      {eventOpen && (
        <EventForm
          event={eventOpen === 'new' ? undefined : eventOpen}
          source={config}
          unit={unit}
          needsSecret={Boolean(data.readOnly)}
          onSecret={(secret) => setConfig({ ...config, apiSecret: secret })}
          onSaved={() => void load(true)}
          onClose={() => setEventOpen(null)}
        />
      )}
      {settingsOpen && (
        <ConnectionModal
          config={config}
          onClose={() => setSettingsOpen(false)}
          onSecret={(apiSecret) => setConfig({ ...config, apiSecret })}
          personalForecast={data.personalForecast}
          onForecastChanged={() => load(false)}
        />
      )}
      {splashOpen && <SplashScreen onDone={() => setSplashOpen(false)} />}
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
