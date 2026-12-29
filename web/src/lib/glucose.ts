import type {
  AgpBucket,
  ClinicalStats,
  GlucosePoint,
  GlucoseUnit,
  TrendDirection,
} from '../types';

export const MGDL_PER_MMOL = 18.0182;

export function formatGlucose(mgdl: number, unit: GlucoseUnit): string {
  if (!Number.isFinite(mgdl)) return '--';
  if (unit === 'mmol/L') {
    return (mgdl / MGDL_PER_MMOL).toFixed(1);
  }
  return String(Math.round(mgdl));
}

export function formatDelta(deltaMgdl: number | undefined, unit: GlucoseUnit): string {
  if (deltaMgdl === undefined || !Number.isFinite(deltaMgdl)) return '—';
  if (Math.round(deltaMgdl) === 0) return 'Sin cambio';
  const sign = deltaMgdl > 0 ? '+' : '';
  if (unit === 'mmol/L') {
    const v = deltaMgdl / MGDL_PER_MMOL;
    return `${sign}${v.toFixed(1)} mmol/L`;
  }
  return `${sign}${Math.round(deltaMgdl)} mg/dL`;
}

/**
 * Rangos del consenso internacional de monitoreo continuo (Battelino et al., 2019), en mg/dL.
 * Fijan colores y estadísticas; lo que cada quien ajusta son los límites de alerta (alerts.ts).
 */
export const STANDARD = { veryLow: 54, low: 70, high: 180, veryHigh: 250 } as const;

export type GlucoseZone = 'very-low' | 'low' | 'in-range' | 'high' | 'very-high';

export function getGlucoseZone(
  mgdl: number,
  lowLimit: number = STANDARD.low,
  highLimit: number = STANDARD.high
): GlucoseZone {
  if (mgdl < STANDARD.veryLow) return 'very-low';
  if (mgdl < lowLimit) return 'low';
  if (mgdl <= highLimit) return 'in-range';
  if (mgdl <= STANDARD.veryHigh) return 'high';
  return 'very-high';
}

export function getZoneColorVar(zone: GlucoseZone): string {
  switch (zone) {
    case 'very-low':
      return 'var(--very-low)';
    case 'low':
      return 'var(--low)';
    case 'in-range':
      return 'var(--in-range)';
    case 'high':
      return 'var(--high)';
    case 'very-high':
      return 'var(--very-high)';
  }
}

export function getZoneLabel(zone: GlucoseZone): string {
  switch (zone) {
    case 'very-low':
      return 'Muy baja';
    case 'low':
      return 'Baja';
    case 'in-range':
      return 'En rango';
    case 'high':
      return 'Alta';
    case 'very-high':
      return 'Muy alta';
  }
}

export function directionFromRate(mgdlPerMin: number): TrendDirection {
  if (mgdlPerMin >= 3.0) return 'DoubleUp';
  if (mgdlPerMin >= 2.0) return 'SingleUp';
  if (mgdlPerMin >= 1.0) return 'FortyFiveUp';
  if (mgdlPerMin <= -3.0) return 'DoubleDown';
  if (mgdlPerMin <= -2.0) return 'SingleDown';
  if (mgdlPerMin <= -1.0) return 'FortyFiveDown';
  return 'Flat';
}

export function getTrendMeta(direction: TrendDirection): {
  symbol: string;
  label: string;
  angleDeg: number;
} {
  switch (direction) {
    case 'DoubleUp':
      return { symbol: '⇈', label: 'Subiendo rápido', angleDeg: -90 };
    case 'SingleUp':
      return { symbol: '↑', label: 'Subiendo', angleDeg: -90 };
    case 'FortyFiveUp':
      return { symbol: '↗', label: 'Subiendo lento', angleDeg: -45 };
    case 'Flat':
      return { symbol: '→', label: 'Estable', angleDeg: 0 };
    case 'FortyFiveDown':
      return { symbol: '↘', label: 'Bajando lento', angleDeg: 45 };
    case 'SingleDown':
      return { symbol: '↓', label: 'Bajando', angleDeg: 90 };
    case 'DoubleDown':
      return { symbol: '⇊', label: 'Bajando rápido', angleDeg: 90 };
    default:
      return { symbol: '·', label: 'Sin tendencia', angleDeg: 0 };
  }
}

export function formatAge(timestampMs: number, nowMs = Date.now()): string {
  const diffSec = Math.max(0, Math.floor((nowMs - timestampMs) / 1000));
  if (diffSec < 60) return 'ahora mismo';
  const mins = Math.floor(diffSec / 60);
  if (mins < 60) return `hace ${mins} min`;
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return `hace ${hrs} h`;
  const days = Math.floor(hrs / 24);
  return `hace ${days} d`;
}

export function computeStats(
  points: GlucosePoint[],
  lowLimit: number = STANDARD.low,
  highLimit: number = STANDARD.high
): ClinicalStats {
  const n = points.length;
  if (n === 0) {
    return {
      count: 0,
      averageMgdl: 0,
      stdDevMgdl: 0,
      cvPercent: 0,
      gmiPercent: 0,
      veryLowPct: 0,
      lowPct: 0,
      inRangePct: 0,
      highPct: 0,
      veryHighPct: 0,
      minMgdl: 0,
      maxMgdl: 0,
    };
  }

  let sum = 0;
  let minV = points[0].mgdl;
  let maxV = points[0].mgdl;
  let vLow = 0;
  let low = 0;
  let inRange = 0;
  let high = 0;
  let vHigh = 0;

  for (const p of points) {
    const v = p.mgdl;
    sum += v;
    if (v < minV) minV = v;
    if (v > maxV) maxV = v;
    if (v < STANDARD.veryLow) vLow++;
    else if (v < lowLimit) low++;
    else if (v <= highLimit) inRange++;
    else if (v <= STANDARD.veryHigh) high++;
    else vHigh++;
  }

  const mean = sum / n;
  let sq = 0;
  for (const p of points) {
    const d = p.mgdl - mean;
    sq += d * d;
  }
  const sd = Math.sqrt(sq / n);
  const cv = mean > 0 ? (sd / mean) * 100 : 0;
  const gmi = 3.31 + 0.02392 * mean;

  const pct = (c: number) => Math.round((c / n) * 1000) / 10;

  return {
    count: n,
    averageMgdl: Math.round(mean * 10) / 10,
    stdDevMgdl: Math.round(sd * 10) / 10,
    cvPercent: Math.round(cv * 10) / 10,
    gmiPercent: Math.round(gmi * 100) / 100,
    veryLowPct: pct(vLow),
    lowPct: pct(low),
    inRangePct: pct(inRange),
    highPct: pct(high),
    veryHighPct: pct(vHigh),
    minMgdl: Math.round(minV),
    maxMgdl: Math.round(maxV),
  };
}

function percentile(sorted: number[], p: number): number {
  if (sorted.length === 0) return 0;
  if (sorted.length === 1) return sorted[0];
  const pos = p * (sorted.length - 1);
  const lo = Math.floor(pos);
  const hi = Math.ceil(pos);
  if (lo === hi) return Math.round(sorted[lo] * 10) / 10;
  const frac = pos - lo;
  return Math.round((sorted[lo] * (1 - frac) + sorted[hi] * frac) * 10) / 10;
}

export function computeAgp(points: GlucosePoint[]): AgpBucket[] {
  const hourly: number[][] = Array.from({ length: 24 }, () => []);
  for (const p of points) {
    const h = new Date(p.timestamp).getHours();
    hourly[h].push(p.mgdl);
  }
  return hourly.map((vals, hour) => {
    if (vals.length === 0) {
      return { hour, count: 0, p10: 0, p25: 0, p50: 0, p75: 0, p90: 0 };
    }
    vals.sort((a, b) => a - b);
    return {
      hour,
      count: vals.length,
      p10: percentile(vals, 0.1),
      p25: percentile(vals, 0.25),
      p50: percentile(vals, 0.5),
      p75: percentile(vals, 0.75),
      p90: percentile(vals, 0.9),
    };
  });
}
