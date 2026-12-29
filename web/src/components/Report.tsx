import { ArrowLeft, Download, Printer } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import type { ConnectionConfig, GlucosePoint, GlucoseUnit, TreatmentEvent } from '../types';
import { formatGlucose, STANDARD } from '../lib/glucose';
import { downloadExport, fetchReport } from '../lib/nivela';
import { localReport, REPORT_DAYS, type DaySummary, type ReportData } from '../lib/report';
import { AgpChart } from './AgpChart';
import { Logo } from './Logo';
import { RangeBar, rangeShares } from './RangeBar';

interface ReportProps {
  config: ConnectionConfig;
  unit: GlucoseUnit;
  points: GlucosePoint[];
  treatments: TreatmentEvent[];
  now: number;
  onClose: () => void;
}

const longDate = new Intl.DateTimeFormat('es-MX', { day: 'numeric', month: 'long', year: 'numeric' });
/** «2026-12-29» es un día del calendario, no un instante: se lee en la hora local. */
const dayName = (date: string) =>
  new Date(`${date}T12:00`).toLocaleDateString('es-MX', { weekday: 'short', day: 'numeric', month: 'short' });

export function Report({ config, unit, points, treatments, now, onClose }: ReportProps) {
  const [days, setDays] = useState<number>(14);
  const [data, setData] = useState<ReportData | null>(null);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  const [saving, setSaving] = useState<'csv' | 'json' | null>(null);
  const [saveError, setSaveError] = useState('');
  const title = useRef<HTMLHeadingElement | null>(null);
  const hosted = config.mode === 'nivela';
  const local = useRef({ points, treatments, now });
  local.current = { points, treatments, now };
  const ready = points.length > 0;

  useEffect(() => {
    title.current?.focus({ preventScroll: true });
  }, []);

  // El navegador propone este título como nombre del PDF
  useEffect(() => {
    const before = document.title;
    document.title = `Nivela, reporte de ${days} días, ${new Date().toLocaleDateString('sv-SE')}`;
    return () => {
      document.title = before;
    };
  }, [days]);

  // Se calcula al abrir o cambiar de periodo, no con cada lectura: un reporte no debe moverse al leerlo
  useEffect(() => {
    let alive = true;
    setError('');
    if (!hosted) {
      const l = local.current;
      setData(ready ? localReport(l.points, l.treatments.map((t) => t.timestamp), days, l.now) : null);
      return;
    }
    fetchReport(config, days).then(
      (r) => alive && setData(r),
      (e: unknown) => alive && setError(e instanceof Error ? e.message : 'No se pudo preparar el reporte.')
    );
    return () => {
      alive = false;
    };
  }, [config, hosted, days, attempt, ready]);

  const save = async (format: 'csv' | 'json') => {
    if (saving) return;
    setSaving(format);
    setSaveError('');
    try {
      await downloadExport(config, format, days);
    } catch (e) {
      setSaveError(e instanceof Error ? e.message : 'No se pudo descargar.');
    }
    setSaving(null);
  };

  const loading = !error && data?.days !== days;
  const g = (v: number) => formatGlucose(v, unit);
  const stats = data?.stats;
  const covered = data?.daily.length ?? 0;
  const shares = stats && rangeShares(stats);

  return (
    <div className="report gutter safe-bottom mx-auto max-w-4xl">
      <nav aria-label="Reporte" className="no-print safe-top flex flex-wrap items-center justify-between gap-3">
        <button type="button" onClick={onClose} className="btn-quiet flex items-center gap-2">
          <ArrowLeft aria-hidden="true" className="h-5 w-5 shrink-0" />
          Volver
        </button>
        <div role="group" aria-label="Periodo del reporte" className="flex flex-wrap gap-2">
          {REPORT_DAYS.map((d) => (
            <button
              key={d}
              type="button"
              aria-pressed={d === days}
              onClick={() => setDays(d)}
              className="min-h-12 rounded-full px-5 text-base font-semibold"
              style={d === days ? { backgroundColor: 'var(--ink)', color: 'var(--surface)' } : { backgroundColor: 'var(--surface-subtle)' }}
            >
              {d} días
            </button>
          ))}
        </div>
      </nav>

      <article aria-busy={loading} className="report-body mt-8 sm:mt-12">
        <header className="flex flex-wrap items-end justify-between gap-x-8 gap-y-4">
          <div className="min-w-0">
            <h1 ref={title} tabIndex={-1} className="font-display text-[min(2.5rem,10vw)] font-bold leading-tight tracking-tight outline-none">
              Reporte de glucosa
            </h1>
            <p className="mt-1 text-[1.0625rem]" style={{ color: 'var(--muted)' }}>
              {data ? longDate.formatRange(data.fromMs, data.toMs) : 'Preparando el reporte…'}
            </p>
          </div>
          <Logo className="report-logo h-8 w-auto" />
        </header>

        {config.mode === 'demo' && <p className="report-note">Datos de demostración, no son de una persona.</p>}

        {error ? (
          <div role="alert" className="panel mt-6 flex flex-wrap items-center justify-between gap-4 p-[24px]">
            <p>
              <strong className="font-semibold">No se pudo preparar el reporte.</strong> {error}
            </p>
            <button type="button" className="btn-primary" onClick={() => setAttempt(attempt + 1)}>
              Reintentar
            </button>
          </div>
        ) : !data || !stats || !shares ? null : stats.count === 0 ? (
          <p className="report-note">No hay lecturas en estos {data.days} días.</p>
        ) : (
          <div style={{ opacity: loading ? 0.5 : 1 }}>
            {covered < data.days && (
              <p className="report-note">
                <strong className="font-semibold">
                  Solo hay lecturas de {covered} {covered === 1 ? 'día' : 'días'}
                </strong>
                , de los {data.days} que pediste. {covered < 14 && 'Para sacar conclusiones se recomiendan al menos 14.'}
              </p>
            )}

            <section aria-labelledby="r-range" className="panel report-block">
              <h2 id="r-range" className="sr-only">
                Tiempo en rango
              </h2>
              <p className="flex flex-wrap items-baseline gap-x-4 gap-y-2">
                <span className="font-display tnum text-[min(5rem,20vw)] font-bold leading-[0.85] tracking-[-0.03em]">{shares[2].whole} %</span>
                <span className="text-lg">
                  del tiempo en rango, entre {g(STANDARD.low)} y {g(STANDARD.high)} {unit}
                </span>
              </p>
              <div className="mt-7">
                <RangeBar shares={shares} empty={false} />
              </div>
              <dl className="report-figures">
                <Figure name="Promedio" value={g(stats.averageMgdl)} note={unit} />
                <Figure name="GMI, HbA1c estimada" value={`${stats.gmiPercent.toFixed(1)} %`} />
                <Figure name="Variabilidad, CV" value={`${stats.cvPercent.toFixed(1)} %`} />
                <Figure name="Mínima y máxima" value={`${g(stats.minMgdl)} a ${g(stats.maxMgdl)}`} note={unit} />
                <Figure name="Lecturas" value={stats.count.toLocaleString('es-MX')} />
                <Figure name="Eventos registrados" value={data.treatmentsCount.toLocaleString('es-MX')} />
              </dl>
            </section>

            <section aria-labelledby="r-pattern" className="panel report-block">
              <h2 id="r-pattern" className="font-display text-2xl font-semibold tracking-tight">
                Patrón de 24 horas
              </h2>
              <p className="mb-5 mt-1 text-base" style={{ color: 'var(--muted)' }}>
                La línea es la mediana de cada hora, en {unit}. La franja de adentro reúne la mitad de las lecturas y la de
                afuera, 8 de cada 10.
              </p>
              {/* El papel tiene otro ancho que la pantalla: se dibuja aparte, a su medida */}
              {[undefined, 660].map((width) => (
                <div key={width ?? 'screen'} className={width ? 'hidden print:block' : 'print:hidden'}>
                  <AgpChart still width={width} points={[]} now={now} buckets={data.agp} unit={unit} lowLimit={STANDARD.low} highLimit={STANDARD.high} />
                </div>
              ))}
            </section>

            <section className="panel report-block report-days">
              <table>
                <caption className="font-display text-2xl font-semibold tracking-tight">Día por día</caption>
                <thead>
                  <tr>
                    <th scope="col">Día</th>
                    <th scope="col">Bajo, en rango y alto</th>
                    <th scope="col">En rango</th>
                    <th scope="col">Promedio</th>
                    <th scope="col">Mínima</th>
                    <th scope="col">Máxima</th>
                    <th scope="col">Lecturas</th>
                  </tr>
                </thead>
                <tbody>
                  {[...data.daily].sort((a, b) => b.date.localeCompare(a.date)).map((d) => (
                    <tr key={d.date}>
                      <th scope="row">{dayName(d.date)}</th>
                      <td className="day-bar">
                        <DayBar day={d} />
                      </td>
                      <td data-label="En rango">{Math.round(d.inRangePct)} %</td>
                      <td data-label="Promedio">{g(d.averageMgdl)}</td>
                      <td data-label="Mínima">{g(d.minMgdl)}</td>
                      <td data-label="Máxima">{g(d.maxMgdl)}</td>
                      <td data-label="Lecturas">{d.count.toLocaleString('es-MX')}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </section>

            <p className="mt-6 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
              Rangos del consenso internacional: muy baja, menos de {g(STANDARD.veryLow)}; baja, menos de {g(STANDARD.low)}; alta,
              más de {g(STANDARD.high)}; muy alta, más de {g(STANDARD.veryHigh)} {unit}. Generado con Nivela el{' '}
              {longDate.format(data.toMs)} a partir del sensor. Es informativo y no sustituye el consejo de tu equipo médico.
            </p>
          </div>
        )}
      </article>

      {data && stats?.count !== 0 && !error && (
        <div className="no-print mt-8 flex flex-wrap items-center gap-3">
          <button type="button" className="btn-primary flex items-center gap-2" onClick={() => window.print()}>
            <Printer aria-hidden="true" className="h-5 w-5 shrink-0" />
            Imprimir o guardar PDF
          </button>
          {hosted &&
            (['csv', 'json'] as const).map((f) => (
              <button key={f} type="button" className="btn-quiet flex items-center gap-2" aria-disabled={saving !== null} onClick={() => void save(f)}>
                <Download aria-hidden="true" className="h-5 w-5 shrink-0" />
                {saving === f ? 'Descargando…' : `Descargar ${f.toUpperCase()}`}
              </button>
            ))}
          <p role="alert" className="w-full text-[0.9375rem] font-semibold empty:hidden">
            {saveError}
          </p>
        </div>
      )}
    </div>
  );
}

function Figure(p: { name: string; value: string; note?: string }) {
  return (
    <div>
      <dt className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        {p.name}
      </dt>
      <dd className="font-display tnum mt-0.5 text-2xl font-semibold">
        {p.value}
        {p.note && <span className="ml-1.5 text-[0.9375rem] font-medium">{p.note}</span>}
      </dd>
    </div>
  );
}

function DayBar({ day }: { day: DaySummary }) {
  const parts = [
    { name: 'bajo', pct: day.lowPct, color: 'var(--low)' },
    { name: 'en rango', pct: day.inRangePct, color: 'var(--in-range)' },
    { name: 'alto', pct: day.highPct, color: 'var(--high)' },
  ].filter((p) => p.pct > 0);
  return (
    <span className="flex h-3 min-w-24 gap-[2px] overflow-hidden rounded-full" role="img" aria-label={parts.map((p) => `${Math.round(p.pct)} % ${p.name}`).join(', ')}>
      {parts.map((p) => (
        <span key={p.name} style={{ backgroundColor: p.color, flex: `${p.pct} 0 3px` }} />
      ))}
    </span>
  );
}
