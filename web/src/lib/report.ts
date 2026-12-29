import type { AgpBucket, ClinicalStats, GlucosePoint } from '../types';
import { computeAgp, computeStats, STANDARD } from './glucose';

export const REPORT_DAYS = [7, 14, 30] as const;

export interface DaySummary {
  /** AAAA-MM-DD */
  date: string;
  count: number;
  averageMgdl: number;
  minMgdl: number;
  maxMgdl: number;
  inRangePct: number;
  lowPct: number;
  highPct: number;
}

/** Misma forma que GET /api/nivela/report. */
export interface ReportData {
  days: number;
  fromMs: number;
  toMs: number;
  stats: ClinicalStats;
  agp: AgpBucket[];
  daily: DaySummary[];
  treatmentsCount: number;
}

const dayKey = (ts: number) => {
  const d = new Date(ts);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
};

/** Con Juggluco o en la demostración no hay servidor que lo calcule: sale de lo ya cargado (7 días). */
export function localReport(points: GlucosePoint[], events: number[], days: number, now: number): ReportData {
  const from = now - days * 86_400_000;
  const used = points.filter((p) => p.timestamp >= from);
  const byDay = new Map<string, GlucosePoint[]>();
  for (const p of used) {
    const key = dayKey(p.timestamp);
    byDay.set(key, [...(byDay.get(key) ?? []), p]);
  }
  return {
    days,
    fromMs: from,
    toMs: now,
    stats: computeStats(used, STANDARD.low, STANDARD.high),
    agp: computeAgp(used),
    daily: [...byDay].map(([date, list]) => {
      const s = computeStats(list, STANDARD.low, STANDARD.high);
      return {
        date,
        count: s.count,
        averageMgdl: s.averageMgdl,
        minMgdl: s.minMgdl,
        maxMgdl: s.maxMgdl,
        inRangePct: s.inRangePct,
        lowPct: s.lowPct + s.veryLowPct,
        highPct: s.highPct + s.veryHighPct,
      };
    }),
    treatmentsCount: events.filter((ts) => ts >= from).length,
  };
}
