import type { GlucosePoint, TreatmentEvent } from '../types';

const MIN = 60_000;
export const EFFECT_MS = 3 * 60 * MIN;

/** Índice de la lectura más cercana (los puntos vienen ordenados por hora). */
export function nearestIndex(points: { timestamp: number }[], ts: number): number {
  let lo = 0;
  let hi = points.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (points[mid].timestamp < ts) lo = mid + 1;
    else hi = mid;
  }
  return lo > 0 && ts - points[lo - 1].timestamp < points[lo].timestamp - ts ? lo - 1 : lo;
}

function readingAt(points: GlucosePoint[], ts: number, tolerance: number): GlucosePoint | null {
  if (points.length === 0) return null;
  const p = points[nearestIndex(points, ts)];
  return Math.abs(p.timestamp - ts) <= tolerance ? p : null;
}

export interface EventEffect {
  before: GlucosePoint;
  /** El punto más alto tras una comida; el más bajo si solo hubo insulina o ejercicio. */
  extreme: GlucosePoint;
  isPeak: boolean;
  after2h: GlucosePoint | null;
  /** Aún no pasan 3 h desde el evento. */
  ongoing: boolean;
  /** Otro evento cae dentro de las 3 h, así que el cambio no es solo de este. */
  overlaps: TreatmentEvent | null;
}

/** Describe lo que hizo la glucosa en las 3 h siguientes. Es descriptivo: no atribuye causa. */
export function describeEffect(
  event: TreatmentEvent,
  points: GlucosePoint[],
  events: TreatmentEvent[],
  now: number
): EventEffect | null {
  const before = readingAt(points, event.timestamp, 15 * MIN);
  const end = event.timestamp + EFFECT_MS;
  const after = points.filter((p) => p.timestamp > event.timestamp && p.timestamp <= end);
  if (!before || after.length === 0) return null;
  const isPeak = Boolean(event.carbs);
  const extreme = after.reduce((best, p) => ((isPeak ? p.mgdl > best.mgdl : p.mgdl < best.mgdl) ? p : best));
  return {
    before,
    extreme,
    isPeak,
    after2h: readingAt(points, event.timestamp + 120 * MIN, 10 * MIN),
    ongoing: end > now,
    overlaps:
      events.find(
        (e) => e.id !== event.id && (e.carbs || e.insulin) && e.timestamp > event.timestamp && e.timestamp < end
      ) ?? null,
  };
}
