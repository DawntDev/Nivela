import type { ConnectionConfig, GlucosePoint, TreatmentEvent } from '../types';
import { normalizePoints, parseDirection, type FetchResult } from './juggluco';

/** El servidor respondió, pero no es un backend de Nivela (p. ej. nginx devolviendo la SPA). */
export class NotNivelaError extends Error {}

interface ApiEntry {
  _id: string;
  sgv: number;
  date: number;
  direction?: string;
  delta?: number;
  device?: string;
  sensorId?: string;
  sensorType?: string;
}

interface ApiTreatment {
  _id: string;
  eventType: string;
  timestamp: number;
  carbs?: number;
  insulin?: number;
  duration?: number;
  notes?: string;
  enteredBy?: string;
}

interface ApiOverview {
  serverTime: number;
  entries: ApiEntry[];
  treatments: ApiTreatment[];
  activeSensors: string[];
}

type Source = Pick<ConnectionConfig, 'baseUrl' | 'apiSecret' | 'shareToken'>;

const base = (src: Source) => src.baseUrl.trim().replace(/\/+$/, '');

async function getOverview(src: Source, hours: number): Promise<ApiOverview> {
  const params = new URLSearchParams({ hours: String(hours) });
  if (src.shareToken) params.set('token', src.shareToken);
  const headers: Record<string, string> = {};
  if (src.apiSecret.trim()) headers['api-secret'] = src.apiSecret.trim();

  const res = await fetch(`${base(src)}/api/nivela/overview?${params}`, { headers });
  if (res.status === 401) {
    throw new Error(
      src.shareToken ? 'El enlace compartido caducó o fue revocado.' : 'El servidor pide un secreto válido.'
    );
  }
  const isJson = res.headers.get('content-type')?.includes('json');
  if (res.status === 404 || (res.ok && !isJson)) {
    throw new NotNivelaError('Esa dirección no responde como un servidor Nivela.');
  }
  if (!res.ok) throw new Error(`El servidor respondió con un error ${res.status}.`);
  return (await res.json()) as ApiOverview;
}

const toPoint = (e: ApiEntry): GlucosePoint => ({
  id: e._id,
  timestamp: e.date,
  mgdl: e.sgv,
  direction: parseDirection(e.direction),
  deltaMgdl: e.delta,
  sensor: e.sensorId || e.sensorType || e.device,
});

const toTreatment = (t: ApiTreatment): TreatmentEvent => ({
  id: t._id,
  timestamp: t.timestamp,
  eventType: t.eventType,
  carbs: t.carbs || undefined,
  insulin: t.insulin || undefined,
  duration: t.duration || undefined,
  notes: t.notes?.trim() || undefined,
  enteredBy: t.enteredBy,
});

function toResult(parts: ApiOverview[]): FetchResult {
  const treatments = new Map<string, TreatmentEvent>();
  for (const t of parts.flatMap((p) => p.treatments)) treatments.set(t._id, toTreatment(t));
  return {
    points: normalizePoints(parts.flatMap((p) => p.entries.map(toPoint))),
    treatments: [...treatments.values()].sort((a, b) => b.timestamp - a.timestamp),
    sensors: parts[0].activeSensors,
    fetchedAt: Date.now(),
  };
}

/**
 * Carga completa: 7 días. Se pide además el último día porque el servidor corta la
 * respuesta en 10 000 lecturas empezando por las más antiguas, y con sensores de
 * 1 lectura/min una semana (10 080) dejaría fuera justo las más recientes.
 */
export async function fetchNivelaFull(src: Source): Promise<FetchResult> {
  return toResult(await Promise.all([getOverview(src, 168), getOverview(src, 24)]));
}

/** Actualización ligera: las últimas 2 horas, para sumarlas a lo ya cargado. */
export async function fetchNivelaRecent(src: Source): Promise<FetchResult> {
  return toResult([await getOverview(src, 2)]);
}

export function mergeResults(prev: FetchResult, next: FetchResult): FetchResult {
  const cutoff = next.fetchedAt - 7 * 24 * 3600 * 1000;
  const treatments = new Map(prev.treatments.map((t) => [t.id, t]));
  for (const t of next.treatments) treatments.set(t.id, t);
  return {
    points: normalizePoints([...prev.points, ...next.points]).filter((p) => p.timestamp >= cutoff),
    treatments: [...treatments.values()].sort((a, b) => b.timestamp - a.timestamp),
    sensors: next.sensors.length > 0 ? next.sensors : prev.sensors,
    fetchedAt: next.fetchedAt,
  };
}

/** Avisos en tiempo real (SSE). Devuelve la función para cerrar la conexión. */
export function subscribeNivela(
  src: Source,
  onUpdate: (kind: string) => void,
  onStatus: (live: boolean) => void,
  onReconnect: () => void
): () => void {
  let dropped = false;
  // EventSource no permite cabeceras: la credencial solo puede ir en la URL.
  const params = new URLSearchParams();
  if (src.shareToken) params.set('token', src.shareToken);
  else if (src.apiSecret.trim()) params.set('secret', src.apiSecret.trim());

  const es = new EventSource(`${base(src)}/api/nivela/stream?${params}`);
  es.onopen = () => {
    onStatus(true);
    // El servidor no reenvía lo perdido durante el corte: hay que volver a pedirlo
    if (dropped) onReconnect();
    dropped = false;
  };
  es.onerror = () => {
    dropped = true;
    onStatus(false); // el navegador reintenta solo
  };
  es.addEventListener('update', (ev) => {
    try {
      onUpdate((JSON.parse((ev as MessageEvent<string>).data) as { type: string }).type);
    } catch {
      onUpdate('entries');
    }
  });
  return () => es.close();
}
