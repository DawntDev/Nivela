import type { GlucosePoint } from '../types';

/** Hasta dónde se proyecta la curva. Más allá, sin saber de comidas ni dosis, sería adivinar. */
export const FORECAST_MINUTES = 30;

/** Con una lectura más vieja que esto, la tendencia ya no dice nada del presente. */
export const FORECAST_FRESH_MS = 10 * 60_000;

/** En ventanas más largas, media hora no se distinguiría del borde. */
export const FORECAST_MAX_HOURS = 12;

/** Un punto de la proyección, en mg/dL. `low` y `high` encierran unos dos de cada tres desenlaces. */
export interface ForecastPoint {
  timestamp: number;
  mgdl: number;
  low: number;
  high: number;
}

const WINDOW_MS = 30 * 60_000;
const MAX_STEP_MS = 16 * 60_000;

/** Peso de una lectura según su edad, en minutos: lo reciente manda. */
const MEMORY = 9.0;

/** La tendencia se va apagando: ninguna subida ni bajada sigue recta mucho tiempo. */
const DAMPING = 40.0;

/** Lo que cambia una glucosa sin freno. Más pendiente que esto es ruido del sensor. */
const MAX_SLOPE = 4.0;

/** Error típico a 30 minutos de una proyección que solo mira la curva. */
const SPREAD = 18.0;

const clamp = (v: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, v));

/**
 * Proyección causal: solo usa lecturas ya recibidas. Ajusta una recta a la última media hora, con más peso
 * a lo reciente, y la prolonga amortiguada. No sabe de insulina ni de comida, y por eso lleva su margen.
 *
 * El primer punto es la última lectura, para que la curva continúe sin salto. Vacía si no hay de dónde
 * sacar una tendencia: menos de tres lecturas seguidas o menos de diez minutos.
 */
export function forecast(readings: GlucosePoint[]): ForecastPoint[] {
  const last = readings[readings.length - 1];
  if (!last) return [];

  let first = readings.length - 1;
  while (
    first > 0 &&
    last.timestamp - readings[first - 1].timestamp <= WINDOW_MS &&
    readings[first].timestamp - readings[first - 1].timestamp <= MAX_STEP_MS
  ) {
    first--;
  }
  const recent = readings.slice(first);
  if (recent.length < 3 || last.timestamp - recent[0].timestamp < 10 * 60_000) return [];

  const age = (r: GlucosePoint) => (r.timestamp - last.timestamp) / 60_000;
  let total = 0;
  let meanX = 0;
  let meanY = 0;
  for (const r of recent) {
    const x = age(r);
    const w = Math.exp(x / MEMORY);
    total += w;
    meanX += w * x;
    meanY += w * r.mgdl;
  }
  meanX /= total;
  meanY /= total;

  let xy = 0;
  let xx = 0;
  for (const r of recent) {
    const x = age(r);
    const w = Math.exp(x / MEMORY);
    xy += w * (x - meanX) * (r.mgdl - meanY);
    xx += w * (x - meanX) ** 2;
  }
  const slope = xx > 0 ? clamp(xy / xx, -MAX_SLOPE, MAX_SLOPE) : 0;
  const level = meanY - slope * meanX;
  let sq = 0;
  for (const r of recent) {
    const x = age(r);
    sq += Math.exp(x / MEMORY) * (r.mgdl - level - slope * x) ** 2;
  }
  const noise = Math.sqrt(sq / total);

  // Lo que mide un sensor; si la última lectura ya se sale, la curva no la contradice
  const floor = Math.min(40, last.mgdl);
  const ceiling = Math.max(400, last.mgdl);
  const out: ForecastPoint[] = [];
  for (let minute = 0; minute <= FORECAST_MINUTES; minute += 5) {
    const settle = Math.exp(-minute / 5);
    const value =
      last.mgdl * settle +
      level * (1 - settle) +
      slope * DAMPING * (1 - Math.exp(-minute / DAMPING));
    const margin = noise * (1 - settle) + (SPREAD * minute) / FORECAST_MINUTES;
    out.push({
      timestamp: last.timestamp + minute * 60_000,
      mgdl: clamp(value, floor, ceiling),
      low: clamp(value - margin, floor, ceiling),
      high: clamp(value + margin, floor, ceiling),
    });
  }
  return out;
}

/** La proyección, solo si la última lectura es de ahora. */
export function freshForecast(readings: GlucosePoint[], nowMs: number): ForecastPoint[] {
  const last = readings[readings.length - 1];
  if (!last || nowMs - last.timestamp > FORECAST_FRESH_MS) return [];
  return forecast(readings);
}
