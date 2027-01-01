import { ArrowLeft, Download, FileText, ZoomIn, ZoomOut } from 'lucide-react';
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { ConnectionConfig, GlucosePoint, GlucoseUnit, TreatmentEvent } from '../types';
import { downloadExport } from '../lib/nivela';
import {
  Archive,
  buildReport,
  dateOf,
  daysIn,
  EmptyReportError,
  endOf,
  fileName,
  lastDays,
  REPORT_DAYS,
  startOf,
  withDate,
  type Period,
} from '../lib/report';

interface ReportProps {
  config: ConnectionConfig;
  unit: GlucoseUnit;
  points: GlucosePoint[];
  treatments: TreatmentEvent[];
  now: number;
  onClose: () => void;
}

interface Shown {
  title: string;
  pages: string[];
  pdf: string;
  name: string;
  complete: boolean;
}

const ZOOMS = [1, 1.5, 2, 3];
const day = new Intl.DateTimeFormat('es-MX', { day: 'numeric', month: 'long', year: 'numeric' });

export function Report({ config, unit, points, treatments, now, onClose }: ReportProps) {
  const [period, setPeriod] = useState<Period>(() => lastDays(14, now));
  const [full, setFull] = useState(true);
  const [shown, setShown] = useState<Shown | null>(null);
  const [problem, setProblem] = useState<{ empty: boolean; text: string } | null>(null);
  const [loading, setLoading] = useState(true);
  const [attempt, setAttempt] = useState(0);
  const [zoom, setZoom] = useState(0);
  const [saving, setSaving] = useState<'csv' | 'json' | null>(null);
  const [saveError, setSaveError] = useState('');
  const title = useRef<HTMLHeadingElement | null>(null);
  const sheets = useRef<HTMLDivElement | null>(null);
  const hosted = config.mode === 'nivela';
  const archive = useMemo(() => new Archive(hosted ? config : null), [config, hosted]);
  const loaded = useRef({ points, treatments, now });
  loaded.current = { points, treatments, now };
  const ready = points.length > 0;
  const today = dateOf(now);
  const quick = REPORT_DAYS.find((d) => period.to === today && daysIn(period) === d);

  useEffect(() => {
    title.current?.focus({ preventScroll: true });
  }, []);

  // Se arma al abrir o cambiar algo, no con cada lectura: un reporte no debe moverse al leerlo
  useEffect(() => {
    let alive = true;
    let pdf = '';
    setLoading(true);
    void (async () => {
      try {
        const data = await archive.period(period, loaded.current);
        if (!alive) return;
        if (!data.complete && !data.points.some((p) => p.timestamp >= startOf(period))) throw new Error('El servidor no respondió.');
        const made = await buildReport(period, data, unit, full, Date.now());
        if (!alive) return;
        pdf = URL.createObjectURL(made.pdf);
        setShown({ title: made.title, pages: made.pages, pdf, name: fileName(period), complete: data.complete });
        setProblem(null);
      } catch (e) {
        if (!alive) return;
        setShown(null);
        setProblem(
          e instanceof EmptyReportError
            ? { empty: true, text: 'No hay lecturas en esas fechas.' }
            : { empty: false, text: e instanceof Error ? e.message : 'Inténtalo de nuevo.' }
        );
      }
      setLoading(false);
    })();
    return () => {
      alive = false;
      // Con margen: puede estar abriéndose en otra pestaña
      if (pdf) window.setTimeout(() => URL.revokeObjectURL(pdf), 60_000);
    };
  }, [archive, period, full, unit, attempt, ready]);

  const magnify = (step: -1 | 1) => {
    const next = Math.min(Math.max(zoom + step, 0), ZOOMS.length - 1);
    const box = sheets.current;
    if (!box || next === zoom) return;
    // Lo que está a media pantalla se queda ahí, y la hoja crece hacia la derecha: se lee desde la izquierda
    const ratio = ZOOMS[next] / ZOOMS[zoom];
    const left = box.scrollLeft;
    const above = window.innerHeight / 2 - box.getBoundingClientRect().top;
    setZoom(next);
    requestAnimationFrame(() => {
      box.scrollLeft = left * ratio;
      if (above > 0 && window.scrollY > 0) window.scrollBy(0, above * (ratio - 1));
    });
  };

  const save = async (format: 'csv' | 'json') => {
    if (saving) return;
    setSaving(format);
    setSaveError('');
    try {
      const query = quick ? `days=${quick}` : `from=${startOf(period)}&to=${endOf(period) - 1}`;
      await downloadExport(config, format, query, quick ? `nivela-${quick}-dias-${today}` : fileName(period));
    } catch (e) {
      setSaveError(e instanceof Error ? e.message : 'No se pudo descargar.');
    }
    setSaving(null);
  };

  return (
    <main className="report gutter safe-bottom mx-auto max-w-4xl">
      <div className="no-print safe-top">
        <button type="button" onClick={onClose} className="btn-quiet flex items-center gap-2">
          <ArrowLeft aria-hidden="true" className="h-5 w-5 shrink-0" />
          Volver
        </button>
        <h1 ref={title} tabIndex={-1} className="font-display mt-8 text-[min(2.5rem,10vw)] font-bold leading-tight tracking-tight outline-none">
          Reporte de glucosa
        </h1>

        <div role="group" aria-label="Periodo del reporte" className="mt-6 flex flex-wrap gap-2">
          {REPORT_DAYS.map((d) => (
            <Choice key={d} on={d === quick} onClick={() => setPeriod(lastDays(d, now))}>
              {d} días
            </Choice>
          ))}
        </div>
        <div className="mt-4 flex flex-wrap items-end gap-3">
          <DateField label="Desde" value={period.from} max={today} onDate={(d) => setPeriod(withDate(period, 'from', d))} />
          <DateField label="Hasta" value={period.to} max={today} onDate={(d) => setPeriod(withDate(period, 'to', d))} />
          {daysIn(period) > 1 && (
            <div role="group" aria-label="Cuánto incluye" className="flex flex-wrap gap-2">
              <Choice on={!full} onClick={() => setFull(false)}>
                Resumen
              </Choice>
              <Choice on={full} onClick={() => setFull(true)}>
                Completo
              </Choice>
            </div>
          )}
        </div>

        {config.mode === 'demo' && <p className="report-note">Datos de demostración, no son de una persona.</p>}
        {!hosted && period.from < dateOf(now - 7 * 86_400_000) && !problem && (
          <p className="report-note">Aquí solo hay lecturas de los últimos 7 días.</p>
        )}
        {shown && !shown.complete && (
          <div role="alert" className="report-note flex flex-wrap items-center justify-between gap-4">
            <p className="min-w-0 flex-1 basis-60">El servidor no respondió. El reporte solo lleva lo que ya estaba en esta página.</p>
            <button type="button" className="btn-primary" onClick={() => setAttempt(attempt + 1)}>
              Reintentar
            </button>
          </div>
        )}
        {problem && (
          <div role="alert" className="report-note flex flex-wrap items-center justify-between gap-4">
            <p className="min-w-0 flex-1 basis-60">
              {!problem.empty && <strong className="font-semibold">No se pudo preparar el reporte.</strong>} {problem.text}
            </p>
            {!problem.empty && (
              <button type="button" className="btn-primary" onClick={() => setAttempt(attempt + 1)}>
                Reintentar
              </button>
            )}
          </div>
        )}

        {shown && (
          <div className="mt-6 flex flex-wrap items-center gap-3">
            <a href={shown.pdf} target="_blank" rel="noreferrer" className="btn-primary flex items-center gap-2">
              <FileText aria-hidden="true" className="h-5 w-5 shrink-0" />
              Abrir PDF
            </a>
            <a href={shown.pdf} download={`${shown.name}.pdf`} className="btn-quiet flex items-center gap-2">
              <Download aria-hidden="true" className="h-5 w-5 shrink-0" />
              Descargar PDF
            </a>
          </div>
        )}
        <p role="status" className="mt-5 flex min-h-12 items-center pr-28 text-base" style={{ color: 'var(--muted)' }}>
          {loading
            ? 'Preparando el reporte…'
            : shown && `${shown.title}: ${shown.pages.length === 1 ? '1 página' : `${shown.pages.length} páginas`}`}
        </p>
      </div>

      {shown && (
        <div>
          <div role="group" aria-label="Tamaño de las páginas" className="report-zoom no-print">
            <button type="button" className="round-button" aria-label="Alejar" aria-disabled={zoom === 0} onClick={() => magnify(-1)}>
              <ZoomOut aria-hidden="true" className="h-5 w-5" />
            </button>
            <button type="button" className="round-button" aria-label="Acercar" aria-disabled={zoom === ZOOMS.length - 1} onClick={() => magnify(1)}>
              <ZoomIn aria-hidden="true" className="h-5 w-5" />
            </button>
          </div>
          <div
            ref={sheets}
            role="region"
            aria-label={`Páginas del reporte, del ${day.format(startOf(period))} al ${day.format(endOf(period) - 1)}`}
            tabIndex={0}
            aria-busy={loading}
            className="report-sheets"
            style={{ opacity: loading ? 0.5 : 1 }}
          >
            <div style={{ width: `${ZOOMS[zoom] * 100}%` }}>
              {shown.pages.map((svg, i) => (
                <Sheet key={i} svg={svg} />
              ))}
            </div>
          </div>
        </div>
      )}

      {hosted && !problem?.empty && (
        <div className="no-print mt-8 flex flex-wrap items-center gap-3">
          {(['csv', 'json'] as const).map((f) => (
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
    </main>
  );
}

function Choice(p: { on: boolean; onClick: () => void; children: React.ReactNode }) {
  return (
    <button
      type="button"
      aria-pressed={p.on}
      onClick={p.onClick}
      className="min-h-12 rounded-full px-5 text-base font-semibold"
      style={p.on ? { backgroundColor: 'var(--ink)', color: 'var(--surface)' } : { backgroundColor: 'var(--surface-subtle)' }}
    >
      {p.children}
    </button>
  );
}

/** Mientras se escribe con el teclado la fecha pasa por valores a medias: solo cuenta cuando ya es una que vale. */
function DateField(p: { label: string; value: string; max: string; onDate: (date: string) => void }) {
  const [draft, setDraft] = useState(p.value);
  useEffect(() => setDraft(p.value), [p.value]);
  return (
    <label className="min-w-36 flex-1 basis-36 text-[0.9375rem] font-medium sm:max-w-48">
      {p.label}
      <input
        type="date"
        required
        min="2000-01-01"
        max={p.max}
        value={draft}
        className="field"
        onChange={(e) => {
          setDraft(e.target.value);
          if (e.target.validity.valid) p.onDate(e.target.value);
        }}
        onBlur={() => setDraft(p.value)}
      />
    </label>
  );
}

function Sheet({ svg }: { svg: string }) {
  const ref = useRef<HTMLDivElement | null>(null);
  useLayoutEffect(() => {
    ref.current?.replaceChildren(new DOMParser().parseFromString(svg, 'image/svg+xml').documentElement);
  }, [svg]);
  return <div ref={ref} className="report-sheet" />;
}
