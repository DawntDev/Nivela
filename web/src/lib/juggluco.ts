import type { GlucosePoint, TreatmentEvent, TrendDirection } from '../types';
import type { ForecastPoint } from './forecast';
import { directionFromRate } from './glucose';

export interface FetchResult {
  points: GlucosePoint[];
  treatments: TreatmentEvent[];
  /** En una actualización ligera, desde cuándo trae los registros. */
  treatmentsFrom?: number;
  sensors: string[];
  fetchedAt: number;
  /** Solo con servidor Nivela: esta conexión puede ver, pero no registrar ni borrar. */
  readOnly?: boolean;
  forecast?: ForecastPoint[];
  /** Si la predicción usa el historial. Falta si el servidor es anterior a este ajuste. */
  personalForecast?: boolean;
}

function buildUrl(baseUrl: string, apiSecret: string, path: string): string {
  const cleanBase = baseUrl.trim().replace(/\/+$/, '');
  const cleanSecret = apiSecret.trim().replace(/^\/+|\/+$/g, '');
  const cleanPath = path.startsWith('/') ? path : `/${path}`;
  // Juggluco watchserver natively accepts /<api_secret>/<endpoint>
  if (cleanSecret) {
    return `${cleanBase}/${encodeURIComponent(cleanSecret)}${cleanPath}`;
  }
  return `${cleanBase}${cleanPath}`;
}

export function parseDirection(raw?: string): TrendDirection {
  const valid: TrendDirection[] = [
    'DoubleUp',
    'SingleUp',
    'FortyFiveUp',
    'Flat',
    'FortyFiveDown',
    'SingleDown',
    'DoubleDown',
  ];
  if (raw && valid.includes(raw as TrendDirection)) {
    return raw as TrendDirection;
  }
  return 'NONE';
}

export function normalizePoints(points: GlucosePoint[]): GlucosePoint[] {
  const sorted = [...points].sort((a, b) => a.timestamp - b.timestamp);
  // Deduplicate timestamps closer than 20s
  const dedup: GlucosePoint[] = [];
  for (const p of sorted) {
    const prev = dedup[dedup.length - 1];
    if (prev && Math.abs(p.timestamp - prev.timestamp) < 20_000) {
      dedup[dedup.length - 1] = p;
    } else {
      dedup.push(p);
    }
  }
  for (let i = 1; i < dedup.length; i++) {
    const prev = dedup[i - 1];
    const curr = dedup[i];
    const dtMin = (curr.timestamp - prev.timestamp) / 60_000;
    if (dtMin > 0 && dtMin <= 15) {
      const diff = curr.mgdl - prev.mgdl;
      if (curr.deltaMgdl === undefined) {
        curr.deltaMgdl = Math.round(diff * 10) / 10;
      }
      if (curr.direction === 'NONE') {
        curr.direction = directionFromRate(diff / dtMin);
      }
    } else if (curr.direction === 'NONE') {
      curr.direction = 'Flat';
    }
  }
  if (dedup.length > 0 && dedup[0].direction === 'NONE') {
    dedup[0].direction = 'Flat';
  }
  return dedup;
}

/**
 * Parse Juggluco's native TSV stream endpoint (/x/stream?mg/dL&header&duration=...)
 * Works across ALL sensors supported by Juggluco (Libre 2/2+/3/3+, Dexcom G7/ONE+,
 * Sibionics, AiDEX X / LinX, Accu-Chek SmartGuide, CareSens Air, etc.).
 */
function parseJugglucoStreamTsv(tsv: string): GlucosePoint[] {
  const lines = tsv
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean);
  if (lines.length === 0) return [];

  let startIdx = 0;
  let sensorCol = 0;
  let unixCol = 2;
  let valCol = 5;
  let rateCol = 6;

  const firstCols = lines[0].split('\t').map((c) => c.toLowerCase());
  if (firstCols.some((c) => c.includes('unixtime') || c.includes('mg/dl') || c.includes('sensor'))) {
    startIdx = 1;
    const findIdx = (needles: string[], fallback: number) => {
      const idx = firstCols.findIndex((c) => needles.some((n) => c.includes(n)));
      return idx >= 0 ? idx : fallback;
    };
    sensorCol = findIdx(['sensorid', 'sensor'], 0);
    unixCol = findIdx(['unixtime', 'time'], 2);
    valCol = findIdx(['mg/dl', 'mmol', 'glucose', 'value'], 5);
    rateCol = findIdx(['change', 'rate'], 6);
  }

  const out: GlucosePoint[] = [];
  for (let i = startIdx; i < lines.length; i++) {
    const cols = lines[i].split('\t');
    if (cols.length < 4) continue;

    const rawSec = Number(cols[unixCol]);
    const rawVal = Number(cols[valCol]);
    if (!Number.isFinite(rawSec) || !Number.isFinite(rawVal) || rawVal < 18 || rawVal > 800) {
      continue;
    }

    const ts = rawSec > 1e12 ? rawSec : rawSec * 1000;
    const rate = rateCol < cols.length ? Number(cols[rateCol]) : NaN;
    const sensor = sensorCol < cols.length ? cols[sensorCol]?.trim() : undefined;

    out.push({
      id: `jg_${ts}_${i}`,
      timestamp: ts,
      mgdl: Math.round(rawVal),
      direction: Number.isFinite(rate) ? directionFromRate(rate) : 'NONE',
      sensor: sensor || 'Juggluco',
    });
  }
  return out;
}

interface RawNsEntry {
  _id?: string;
  sgv?: number;
  date?: number;
  dateString?: string;
  direction?: string;
  delta?: number;
  device?: string;
}

interface RawNsTreatment {
  _id?: string;
  eventType?: string;
  created_at?: string;
  timestamp?: number;
  carbs?: number;
  insulin?: number;
  duration?: number;
  notes?: string;
  enteredBy?: string;
}

export async function fetchFromJuggluco(
  baseUrl: string,
  apiSecret: string,
  hours: number
): Promise<FetchResult> {
  const durationSec = Math.max(3600, Math.round(hours * 3600));
  // Request 7 days in background if user wants AGP, capped reasonably
  const fetchDurationSec = Math.max(durationSec, 7 * 24 * 3600);
  const headers: Record<string, string> = {};
  if (apiSecret.trim()) {
    headers['api-secret'] = apiSecret.trim();
  }

  let points: GlucosePoint[] = [];

  // 1) Try Juggluco native /x/stream first (gives exact sensor IDs & full 1-min resolution)
  try {
    const streamUrl = buildUrl(
      baseUrl,
      apiSecret,
      `/x/stream?mg/dL&header&duration=${fetchDurationSec}`
    );
    const res = await fetch(streamUrl, { headers });
    if (res.ok) {
      const text = await res.text();
      points = parseJugglucoStreamTsv(text);
    }
  } catch {
    // Fallback to Nightscout-compatible /sgv.json below
  }

  // 2) Fallback to /sgv.json (works with Juggluco, juggluco-server, Nightscout, xDrip)
  if (points.length === 0) {
    const count = Math.min(2500, Math.max(288, Math.ceil((fetchDurationSec / 60) * 1.1)));
    const sgvUrl = buildUrl(baseUrl, apiSecret, `/sgv.json?count=${count}`);
    const res = await fetch(sgvUrl, { headers });
    if (!res.ok) {
      throw new Error(`Servidor respondió ${res.status} (${res.statusText || 'Error'})`);
    }
    const json: unknown = await res.json();
    // Juggluco returns `{}` (empty object) instead of `[]` when a new sensor is in warmup
    const rows: RawNsEntry[] = Array.isArray(json)
      ? (json as RawNsEntry[])
      : json && typeof json === 'object' && Object.keys(json as Record<string, unknown>).length === 0
        ? []
        : (() => {
            throw new Error('Respuesta inesperada de /sgv.json');
          })();
    points = rows
      .filter((e) => typeof e.sgv === 'number' && e.sgv >= 18 && e.sgv <= 800)
      .map((e, idx) => {
        const ts =
          typeof e.date === 'number'
            ? e.date
            : e.dateString
              ? Date.parse(e.dateString)
              : Date.now();
        return {
          id: e._id || `sgv_${ts}_${idx}`,
          timestamp: ts,
          mgdl: Math.round(e.sgv as number),
          direction: parseDirection(e.direction),
          deltaMgdl: typeof e.delta === 'number' ? e.delta : undefined,
          sensor: e.device || 'Juggluco',
        };
      });
  }

  // 3) Fetch treatments/events (optional — never fail the main glucose view if unavailable)
  let treatments: TreatmentEvent[] = [];
  try {
    const trtUrl = buildUrl(baseUrl, apiSecret, '/api/v1/treatments?count=120');
    const trtRes = await fetch(trtUrl, { headers });
    if (trtRes.ok) {
      const rawTrt = (await trtRes.json()) as RawNsTreatment[];
      if (Array.isArray(rawTrt)) {
        treatments = rawTrt
          .map((t, idx) => {
            const ts =
              typeof t.timestamp === 'number'
                ? t.timestamp
                : t.created_at
                  ? Date.parse(t.created_at)
                  : NaN;
            if (!Number.isFinite(ts)) return null;
            return {
              id: t._id || `trt_${ts}_${idx}`,
              timestamp: ts,
              eventType: t.eventType || 'Nota',
              carbs: typeof t.carbs === 'number' && t.carbs > 0 ? t.carbs : undefined,
              insulin: typeof t.insulin === 'number' && t.insulin > 0 ? t.insulin : undefined,
              duration: typeof t.duration === 'number' && t.duration > 0 ? t.duration : undefined,
              notes: t.notes?.trim() || undefined,
              enteredBy: t.enteredBy || 'Juggluco',
            } as TreatmentEvent;
          })
          .filter((x): x is TreatmentEvent => x !== null)
          .sort((a, b) => b.timestamp - a.timestamp);
      }
    }
  } catch {
    // Ignore optional treatments error
  }

  const normalized = normalizePoints(points);
  const sensorSet = new Set<string>();
  for (const p of normalized.slice(-500)) {
    if (p.sensor) sensorSet.add(p.sensor);
  }

  return {
    points: normalized,
    treatments,
    sensors: Array.from(sensorSet),
    fetchedAt: Date.now(),
  };
}

/**
 * Generates a physiologically realistic 7-day multi-sensor demo dataset in the browser
 * so anyone can explore Nivela immediately before connecting a live Juggluco instance.
 */
export function generateDemoDataset(): FetchResult {
  const now = Date.now();
  const alignedNow = now - (now % 60_000);
  const start = alignedNow - 7 * 24 * 3600 * 1000;
  const stepMs = 5 * 60 * 1000;

  const rawPoints: GlucosePoint[] = [];
  const treatments: TreatmentEvent[] = [];

  const mealTemplates = [
    { hour: 8, carbs: 42, insulin: 4.0, notes: 'Desayuno: avena con fruta' },
    { hour: 14, carbs: 62, insulin: 5.5, notes: 'Comida: arroz, pollo y ensalada' },
    { hour: 20, carbs: 34, insulin: 3.0, notes: 'Cena ligera' },
  ];

  // Las últimas horas llevan un episodio propio, contado hacia atrás desde ahora, para que
  // la demostración enseñe las cinco zonas a cualquier hora del día.
  const HOUR = 3_600_000;
  const episodeStart = alignedNow - 7 * HOUR;
  const episode = [
    { hoursAgo: 5.2, eventType: 'Comida / Bolo', carbs: 85, insulin: 4, notes: 'Pizza y refresco' },
    { hoursAgo: 3.9, eventType: 'Corrección', insulin: 4 },
    { hoursAgo: 1.8, eventType: 'Comida', carbs: 15, notes: 'Jugo por glucosa baja' },
  ];
  for (const { hoursAgo, ...e } of episode) {
    treatments.push({
      id: `demo_now_${hoursAgo}`,
      timestamp: alignedNow - hoursAgo * HOUR,
      enteredBy: 'Demo',
      ...e,
    });
  }

  for (let day = 0; day <= 7; day++) {
    const dayDate = new Date(start + day * 24 * 3600 * 1000);
    for (const m of mealTemplates) {
      const mt = new Date(
        dayDate.getFullYear(),
        dayDate.getMonth(),
        dayDate.getDate(),
        m.hour,
        (day * 9) % 30
      ).getTime();
      if (mt >= start && mt <= episodeStart) {
        treatments.push({
          id: `demo_meal_${day}_${m.hour}`,
          timestamp: mt,
          eventType: 'Comida / Bolo',
          carbs: m.carbs,
          insulin: m.insulin,
          notes: m.notes,
          enteredBy: 'Demo',
        });
      }
    }
    if (day % 2 === 1) {
      const et = new Date(
        dayDate.getFullYear(),
        dayDate.getMonth(),
        dayDate.getDate(),
        18,
        15
      ).getTime();
      if (et >= start && et <= episodeStart) {
        treatments.push({
          id: `demo_ex_${day}`,
          timestamp: et,
          eventType: 'Ejercicio',
          duration: 35,
          notes: 'Caminata rápida 35 min',
          enteredBy: 'Demo',
        });
      }
    }
  }

  const valueAt = (ts: number) => {
    const d = new Date(ts);
    const hourFrac = d.getHours() + d.getMinutes() / 60;
    const dayIdx = Math.floor((ts - start) / (24 * 3600 * 1000));

    let val =
      106 +
      9 * Math.sin(((hourFrac - 4) * Math.PI) / 12) +
      ((dayIdx % 3) - 1) * 6;

    const gauss = (center: number, width: number, amp: number) => {
      const diff = hourFrac - center;
      return amp * Math.exp(-(diff * diff) / (2 * width * width));
    };

    const hoursAgo = (alignedNow - ts) / HOUR;
    const routine = Math.min(1, Math.max(0, hoursAgo - 6));

    let meals =
      gauss(9.2, 1.05, 44 + (dayIdx % 2) * 14) +
      gauss(15.2, 1.25, 56 + ((dayIdx + 1) % 3) * 13 + (dayIdx % 4 === 2 ? 85 : 0)) +
      gauss(21.1, 1.05, 32);

    if (dayIdx % 2 === 1) {
      meals -= gauss(18.8, 0.7, 26);
    }
    if (dayIdx % 3 === 1) {
      meals -= gauss(4.5, 0.6, 62);
    }
    val += meals * routine;

    const ago = (center: number, width: number, amp: number) =>
      amp * Math.exp(-((hoursAgo - center) ** 2) / (2 * width * width));
    val += ago(4.1, 0.55, 182) - ago(2, 0.38, 46);

    val += 3.2 * Math.sin(ts / 1_100_000) + 1.6 * Math.cos(ts / 430_000);
    return Math.max(44, Math.min(310, Math.round(val)));
  };

  for (let ts = start; ts <= alignedNow; ts += stepMs) {
    rawPoints.push({
      id: `demo_${ts}`,
      timestamp: ts,
      mgdl: valueAt(ts),
      direction: 'NONE',
      sensor: 'Sensor de demostración',
    });
  }

  const points = normalizePoints(rawPoints);
  treatments.sort((a, b) => b.timestamp - a.timestamp);

  return {
    points,
    treatments,
    sensors: ['Sensor de demostración'],
    fetchedAt: Date.now(),
    // Aquí no hay servidor que prediga: sigue la misma curva inventada
    forecast: Array.from({ length: 7 }, (_, i) => {
      const mgdl = valueAt(alignedNow + i * stepMs);
      return { timestamp: alignedNow + i * stepMs, mgdl, low: mgdl - i * 2.7, high: mgdl + i * 2.7, line: true };
    }),
  };
}
