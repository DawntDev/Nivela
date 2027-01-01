import engineUrl from '../report.wasm.gz?url';
import type { GlucosePoint, GlucoseUnit, TreatmentEvent } from '../types';
import { STANDARD } from './glucose';
import { fetchPeriod, type Source } from './nivela';

export const REPORT_DAYS = [7, 14, 30, 90] as const;
/** Con más, las gráficas ya no dicen nada y se descargarían meses de lecturas. */
const MOST_DAYS = 90;
const DAY = 86_400_000;
/** En una petición caben 100 000 lecturas: dos sensores de una por minuto durante un mes. */
const SPAN_DAYS = 30;

/** Del primer al último día del calendario, `AAAA-MM-DD`, los dos incluidos. */
export interface Period {
  from: string;
  to: string;
}

export const dateOf = (ms: number) => {
  const d = new Date(ms);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
};
const midnight = (date: string) => new Date(`${date}T00:00`).getTime();
// Al mediodía: un cambio de hora no lo mueve de día
const shift = (date: string, days: number) => dateOf(new Date(`${date}T12:00`).getTime() + days * DAY);
export const daysIn = (p: Period) => Math.round((midnight(p.to) - midnight(p.from)) / DAY) + 1;
export const lastDays = (days: number, now: number): Period => ({ from: shift(dateOf(now), 1 - days), to: dateOf(now) });
export const startOf = (p: Period) => midnight(p.from);
export const endOf = (p: Period) => midnight(shift(p.to, 1));
/** «nivela-2026-12-18_2026-12-31», como en la app. */
export const fileName = (p: Period) => `nivela-${p.from === p.to ? p.from : `${p.from}_${p.to}`}`;

/** Cambia un extremo; el otro lo sigue si queda al revés o a más de 90 días. */
export function withDate(p: Period, end: 'from' | 'to', date: string): Period {
  const next = { ...p, [end]: date };
  const other = end === 'from' ? 'to' : 'from';
  if (next.from > next.to) return { from: date, to: date };
  if (daysIn(next) > MOST_DAYS) next[other] = shift(date, end === 'from' ? MOST_DAYS - 1 : 1 - MOST_DAYS);
  return next;
}

export interface ReportInput {
  points: GlucosePoint[];
  treatments: TreatmentEvent[];
  /** Falso si el servidor no respondió y faltan días que quizá tenga. */
  complete: boolean;
}

/** Lo que ya trajo el servidor para un reporte: cambiar de periodo solo pide los días que faltan. */
export class Archive {
  private days = new Set<string>();
  private points: GlucosePoint[] = [];
  private treatments: TreatmentEvent[] = [];
  constructor(private source: Source | null) {}

  /** Las lecturas de un periodo y las de otros tantos días antes, para comparar. `loaded`: los últimos 7 días, ya en la página. */
  async period(p: Period, loaded: { points: GlucosePoint[]; treatments: TreatmentEvent[]; now: number }): Promise<ReportInput> {
    const first = shift(p.from, -daysIn(p));
    let complete = true;
    if (this.source) {
      // El panel carga 7 días exactos: el primero está a medias. Con 10 000 lecturas el servidor cortó la respuesta
      const whole = loaded.points.length > 0 && loaded.points.length < 10_000 ? shift(dateOf(loaded.now), -6) : '9999';
      const spans: Period[] = [];
      for (let day = first; day <= p.to && day < whole; day = shift(day, 1)) {
        if (this.days.has(day)) continue;
        const last = spans[spans.length - 1];
        if (last && shift(last.to, 1) === day && daysIn(last) < SPAN_DAYS) last.to = day;
        else spans.push({ from: day, to: day });
      }
      try {
        const found = await Promise.all(spans.map((s) => fetchPeriod(this.source!, startOf(s), endOf(s))));
        found.forEach((f, i) => {
          this.points.push(...f.points);
          this.treatments.push(...f.treatments);
          for (let day = spans[i].from; day <= spans[i].to; day = shift(day, 1)) this.days.add(day);
        });
      } catch {
        complete = false;
      }
    }
    const [from, to] = [midnight(first), endOf(p)];
    const inside = (t: { timestamp: number }) => t.timestamp >= from && t.timestamp < to;
    // Lo de la página va al final: si se repite, vale lo último que llegó
    const points = new Map([...this.points, ...loaded.points].filter(inside).map((r) => [r.timestamp, r]));
    const treatments = new Map([...this.treatments, ...loaded.treatments].filter(inside).map((t) => [t.id, t]));
    return {
      points: [...points.values()].sort((a, b) => a.timestamp - b.timestamp),
      treatments: [...treatments.values()].sort((a, b) => a.timestamp - b.timestamp),
      complete,
    };
  }
}

/** Como en la app: una comida con su insulina en el mismo registro son dos cosas. */
function toEvents(t: TreatmentEvent) {
  const event = (kind: string, amount?: number) => ({ time_ms: t.timestamp, kind, amount });
  if (t.carbs || t.insulin) {
    return [...(t.carbs ? [event('carbs', t.carbs)] : []), ...(t.insulin ? [event('insulin', t.insulin)] : [])];
  }
  if (t.glucose) return [event('fingerstick', t.glucose)];
  return [t.duration || /exercise|ejercicio/i.test(t.eventType) ? event('exercise', t.duration) : event('note')];
}

/** Los cambios de hora entre los dos instantes, con un día de margen. */
function offsets(from: number, to: number) {
  const quarter = 15 * 60_000;
  const changes: { since_ms: number; offset_ms: number }[] = [];
  for (let ms = Math.floor((from - DAY) / quarter) * quarter; ms <= to + DAY; ms += quarter) {
    const offset_ms = -new Date(ms).getTimezoneOffset() * 60_000;
    if (changes[changes.length - 1]?.offset_ms !== offset_ms) changes.push({ since_ms: ms, offset_ms });
  }
  return changes;
}

export interface BuiltReport {
  title: string;
  /** Cada página, en SVG. */
  pages: string[];
  pdf: Blob;
}
export class EmptyReportError extends Error {}

/** El motor de core/report, el mismo de la app: las cifras, las frases y el dibujo salen de ahí. */
interface Engine {
  memory: WebAssembly.Memory;
  input(length: number): number;
  build(): number;
  pdf(): number;
  pdf_len(): number;
  view(): number;
  view_len(): number;
}

let engine: Promise<Engine> | null = null;

async function load(): Promise<Engine> {
  const res = await fetch(engineUrl);
  if (!res.ok) throw new Error(`El servidor respondió con un error ${res.status}.`);
  const file = await res.blob();
  // Algún servidor lo entrega ya descomprimido
  const zipped = new Uint8Array(await file.slice(0, 1).arrayBuffer())[0] === 0x1f;
  const code = zipped ? new Response(file.stream().pipeThrough(new DecompressionStream('gzip'))) : file;
  return (await WebAssembly.instantiate(await code.arrayBuffer())).instance.exports as unknown as Engine;
}

export async function buildReport(period: Period, input: ReportInput, unit: GlucoseUnit, full: boolean, now: number): Promise<BuiltReport> {
  const json = new TextEncoder().encode(
    JSON.stringify({
      readings: input.points.map((p) => [p.timestamp, p.mgdl]),
      events: input.treatments.flatMap(toEvents),
      ...period,
      now_ms: now,
      offsets: offsets(Math.min(startOf(period), input.points[0]?.timestamp ?? Infinity), Math.max(endOf(period), now)),
      low: STANDARD.low,
      high: STANDARD.high,
      unit,
      language: 'es',
      detail: full ? 'full' : 'summary',
    })
  );
  try {
    const e = await (engine ??= load());
    const at = e.input(json.length);
    new Uint8Array(e.memory.buffer, at, json.length).set(json);
    const problem = e.build();
    if (problem === 2) throw new EmptyReportError();
    if (problem) throw new Error('No se pudo armar el reporte.');
    const view = JSON.parse(new TextDecoder().decode(new Uint8Array(e.memory.buffer, e.view(), e.view_len()))) as Omit<BuiltReport, 'pdf'>;
    return { ...view, pdf: new Blob([new Uint8Array(e.memory.buffer, e.pdf(), e.pdf_len())], { type: 'application/pdf' }) };
  } catch (e) {
    // Si falló la descarga o el motor quedó a medias, el siguiente intento empieza de cero
    if (!(e instanceof EmptyReportError)) engine = null;
    throw e;
  }
}
