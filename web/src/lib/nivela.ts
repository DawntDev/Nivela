import type { ConnectionConfig, GlucosePoint, TreatmentEvent } from '../types';
import { ENTERED_BY, eventName } from './events';
import { normalizePoints, parseDirection, type FetchResult } from './juggluco';

/** El servidor respondió, pero no es un backend de Nivela (p. ej. nginx devolviendo la SPA). */
export class NotNivelaError extends Error {}
/** Falta el secreto o no es el del servidor. */
export class UnauthorizedError extends Error {}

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
  glucose?: number;
  notes?: string;
  enteredBy?: string;
}

interface ApiOverview {
  serverTime: number;
  readOnly: boolean;
  entries: ApiEntry[];
  treatments: ApiTreatment[];
  activeSensors: string[];
  forecast?: { date: number; mgdl: number; low: number; high: number; line: boolean }[];
  personalForecast?: boolean;
}

export type Source = Pick<ConnectionConfig, 'baseUrl' | 'apiSecret' | 'shareToken'>;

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

/** Cualquier otra ruta de la API. Traduce los fallos a algo que se pueda mostrar tal cual. */
async function send(src: Source, method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE', path: string, body?: unknown): Promise<Response> {
  const headers: Record<string, string> = {};
  if (src.apiSecret.trim()) headers['api-secret'] = src.apiSecret.trim();
  if (body) headers['content-type'] = 'application/json';
  const url = new URL(`${base(src)}/api/nivela/${path}`);
  if (src.shareToken) url.searchParams.set('token', src.shareToken);
  let res: Response;
  try {
    res = await fetch(url, { method, headers, body: body ? JSON.stringify(body) : undefined });
  } catch {
    throw new Error('No hay respuesta del servidor. Revisa tu conexión e inténtalo de nuevo.');
  }
  if (res.status === 401) 
    throw new UnauthorizedError(
      src.shareToken ? 'El enlace compartido caducó o fue revocado.' : 'Ese secreto no es el de tu servidor.'
    );
  if (!res.ok) throw new Error(`El servidor respondió con un error ${res.status}. Inténtalo de nuevo.`);
  return res;
}
const request = async <T>(...args: Parameters<typeof send>) => (await (await send(...args)).json()) as T;

/** Lo de unas fechas, desde `from` hasta antes de `to`. Un servidor anterior solo manda los registros de los últimos 30 días. */
export async function fetchPeriod(src: Source, from: number, to: number): Promise<{ points: GlucosePoint[]; treatments: TreatmentEvent[] }> {
  const range = `from=${from}&to=${to - 1}`;
  const [{ entries }, treatments] = await Promise.all([
    request<{ entries: ApiEntry[] }>(src, 'GET', `entries?${range}&limit=100000`),
    request<ApiTreatment[]>(src, 'GET', `treatments?${range}&hours=720&count=10000`),
  ]);
  return {
    points: entries.filter((e) => e.sgv > 0).map(toPoint),
    treatments: treatments.filter((t) => t.timestamp >= from && t.timestamp < to).map(toTreatment),
  };
}

/** Se pide con fetch y no con un enlace para que el secreto vaya en la cabecera y no en la dirección. */
async function download(src: Source, path: string, fileName: string): Promise<void> {
  const blob = await (await send(src, 'GET', path)).blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName;
  a.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 60_000);
}
export const downloadExport = (src: Source, format: 'csv' | 'json', query: string, name: string) =>
  download(src, `export.${format}?${query}`, `${name}.${format}`);

/** Respaldo de la app que mandó un teléfono. Se abre en la app, en Ajustes → Avanzado → Respaldo. */
export interface PhoneBackup {
  id: string;
  /** Nombre del teléfono; vacío si se conectó con el secreto. */
  label: string;
  createdMs: number;
  size: number;
}
export const listBackups = (src: Source) => request<PhoneBackup[]>(src, 'GET', 'backups');
export const downloadBackup = (src: Source, b: PhoneBackup) => download(src, `backups/${b.id}`, `nivela-respaldo-${isoDay(b.createdMs)}.zip`);
export const downloadServerBackup = (src: Source) => download(src, 'admin/backup', `nivela-servidor-${isoDay(Date.now())}.db`);

const isoDay = (ms: number) => new Date(ms).toLocaleDateString('sv-SE');

/** Con el id puesto desde aquí, reintentar tras un corte no lo registra dos veces. */
export const saveEvent = (src: Source, event: TreatmentEvent) =>
  request(src, 'POST', 'treatments', {
    _id: event.id,
    eventType: event.type ?? event.eventType,
    timestamp: event.timestamp,
    created_at: new Date(event.timestamp).toISOString(),
    carbs: event.carbs,
    insulin: event.insulin,
    duration: event.duration,
    glucose: event.glucose,
    notes: event.notes,
    enteredBy: event.enteredBy ?? ENTERED_BY,
    source: 'web',
  });

export const deleteEvent = (src: Source, id: string) =>
  request(src, 'DELETE', `treatments/${encodeURIComponent(id)}`);

/** Vale también para los teléfonos conectados a este servidor. */
export const setPersonalForecast = (src: Source, personalForecast: boolean) =>
  request(src, 'PUT', 'settings', { personalForecast });

export interface ShareLink {
  token: string;
  label: string;
  createdAt: string;
  expiresAt?: string;
}
export const listShares = (src: Source) => request<ShareLink[]>(src, 'GET', 'shares');
/** Sin horas, el enlace no caduca. */
export const createShare = (src: Source, label: string, expireHours?: number) =>
  request<ShareLink>(src, 'POST', 'shares', { label, expireHours });
export const revokeShare = (src: Source, token: string) => request(src, 'DELETE', `shares/${encodeURIComponent(token)}`);
export const shareUrl = (src: Source, token: string) => `${base(src)}/?${new URLSearchParams({ token })}`;

/** Si el servidor deja leer sin secreto ni enlace, revocar un enlace no le quita el acceso a nadie de la red. */
export async function isPublic(src: Source): Promise<boolean> {
  const res = await fetch(`${base(src)}/api/nivela/overview?hours=1`).catch(() => null);
  return Boolean(res?.ok);
}

export interface PairedDevice {
  deviceId: string;
  label: string;
  role: string;
  room?: string;
  createdAt: string;
  lastUsedAt?: string;
  active: boolean;
}
export interface PairCodeResponse {
  code: string;
  role: string;
  room: string;
  label: string;
  createdAt: string;
  expiresAt: string;
  serverUrl: string;
  qrUri: string;
}
export const createPairCode = (src: Source, opts: { role?: string; room?: string; label?: string; ttlMinutes?: number }) =>
  request<PairCodeResponse>(src, 'POST', 'devices/pair-code', {
    role: opts.role ?? 'phone',
    room: opts.room ?? '',
    label: opts.label ?? '',
    ttlMinutes: opts.ttlMinutes ?? 5,
  });
export const listPairedDevices = (src: Source) => request<PairedDevice[]>(src, 'GET', 'devices');
export const revokePairedDevice = (src: Source, deviceId: string) =>
  request(src, 'DELETE', `devices/${encodeURIComponent(deviceId)}`);

export interface Sensor {
  sensorId: string;
  device: string;
  lastSeenMs: number;
  activeDays: number;
  count: number;
}
export interface MeshNode {
  nodeId: string;
  name: string;
  room?: string;
  platform?: string;
  online?: boolean;
  ageSeconds?: number;
  lastSeenMs: number;
  lastSensorId?: string;
  lastRssi?: number;
  /** Hace cuánto oyó un sensor; `null` si nunca. Falta si el servidor es anterior a este dato. */
  sensorAgeSeconds?: number | null;
  /** Hace cuánto oyó cualquier aparato Bluetooth. Falta en nodos anteriores a la 0.2.7 y en Android con la pantalla apagada. */
  bluetoothAgeSeconds?: number;
  entriesRelayed?: number;
  sightingsCount?: number;
  /** Hace cuánto arrancó el nodo. */
  uptimeSecs?: number;
  version?: string;
  /** Lista separada por comas; con `update` el nodo sabe actualizarse solo. */
  capabilities?: string;
  task?: MeshTask;
}
export interface MeshTask {
  id: string;
  type: 'update';
  status: 'pending' | 'running' | 'done' | 'failed';
  detail?: string;
  /** Lo que escribió el actualizador al fallar. Solo llega con permisos de administrador. */
  log?: string;
}
export interface MeshSensorTopology {
  sensorId: string;
  sensorType?: string;
  recommendedNodeId?: string;
  recommendedNodeName?: string;
  recommendedRssi?: number;
  selectionReason?: string;
  activeLease?: {
    sensorId: string;
    leaderNodeId: string;
    leaderName?: string;
    rssi?: number;
  } | null;
}
export interface MeshTopology {
  serverTime: number;
  onlineNodes: number;
  totalNodes: number;
  activeSensors: number;
  nodes: MeshNode[];
  sensors: MeshSensorTopology[];
}
export const listSensors = (src: Source) => request<Sensor[]>(src, 'GET', 'sensors?days=30');
export const listNodes = (src: Source) => request<MeshNode[]>(src, 'GET', 'mesh/nodes');
export const getMeshTopology = async (src: Source): Promise<MeshTopology> => {
  try {
    return await request<MeshTopology>(src, 'GET', 'mesh/topology');
  } catch {
    const nodes = await listNodes(src);
    return {
      serverTime: Date.now(),
      onlineNodes: nodes.filter((n) => n.online).length,
      totalNodes: nodes.length,
      activeSensors: 0,
      nodes,
      sensors: [],
    };
  }
};
export const renameMeshNode = (src: Source, nodeId: string, body: { name?: string; room?: string }) =>
  request<MeshNode>(src, 'PATCH', `mesh/nodes/${encodeURIComponent(nodeId)}`, body);
export const requestNodeUpdate = (src: Source, nodeId: string) =>
  request<MeshNode>(src, 'POST', `mesh/nodes/${encodeURIComponent(nodeId)}/tasks`, { type: 'update' });
export const deleteMeshNode = (src: Source, nodeId: string) =>
  request(src, 'DELETE', `mesh/nodes/${encodeURIComponent(nodeId)}`);

const MESH_RELEASES_URL = 'https://api.github.com/repos/DawntDev/Nivela/releases?per_page=15';
let cachedLatestMesh: { version: string | null; at: number } | null = null;

/** Compara versiones numéricas tipo `0.2.2` vs `0.2.1`. Devuelve true si `candidate` es mayor. */
export function isNewerVersion(candidate: string, current: string): boolean {
  const parse = (v: string) =>
    v
      .replace(/^mesh-v|^v/i, '')
      .split('.')
      .map((p) => Number.parseInt(p, 10) || 0);
  const a = parse(candidate);
  const b = parse(current);
  const len = Math.max(a.length, b.length, 3);
  for (let i = 0; i < len; i++) {
    const diff = (a[i] ?? 0) - (b[i] ?? 0);
    if (diff !== 0) return diff > 0;
  }
  return false;
}

/** Consulta la última versión publicada de la Mesh en GitHub Releases (caché de 10 min). */
export async function fetchLatestMeshVersion(): Promise<string | null> {
  const now = Date.now();
  if (cachedLatestMesh && now - cachedLatestMesh.at < 10 * 60_000) {
    return cachedLatestMesh.version;
  }
  try {
    const res = await fetch(MESH_RELEASES_URL, { headers: { Accept: 'application/vnd.github+json' } });
    if (!res.ok) return cachedLatestMesh?.version ?? null;
    const list = (await res.json()) as Array<{ tag_name?: string; draft?: boolean; prerelease?: boolean }>;
    const match = list.find((r) => !r.draft && !r.prerelease && r.tag_name?.startsWith('mesh-v'));
    const version = match?.tag_name ? match.tag_name.replace(/^mesh-v/, '') : null;
    cachedLatestMesh = { version, at: now };
    return version;
  } catch {
    return cachedLatestMesh?.version ?? null;
  }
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
  eventType: eventName(t.eventType),
  type: t.eventType,
  carbs: t.carbs || undefined,
  insulin: t.insulin || undefined,
  duration: t.duration || undefined,
  glucose: t.glucose || undefined,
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
    readOnly: parts[0].readOnly,
    forecast: parts[0].forecast?.map(({ date, ...p }) => ({ ...p, timestamp: date })),
    personalForecast: parts[0].personalForecast,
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
  const recent = await getOverview(src, 2);
  return { ...toResult([recent]), treatmentsFrom: recent.serverTime - 2 * 3600_000 };
}

export function mergeResults(prev: FetchResult, next: FetchResult): FetchResult {
  const cutoff = next.fetchedAt - 7 * 24 * 3600 * 1000;
  // Lo que ya no viene, de las horas que sí se pidieron, es porque se borró
  const kept = prev.treatments.filter((t) => t.timestamp < (next.treatmentsFrom ?? Infinity));
  const treatments = new Map(kept.map((t) => [t.id, t]));
  for (const t of next.treatments) treatments.set(t.id, t);
  return {
    points: normalizePoints([...prev.points, ...next.points]).filter((p) => p.timestamp >= cutoff),
    treatments: [...treatments.values()].sort((a, b) => b.timestamp - a.timestamp),
    sensors: next.sensors.length > 0 ? next.sensors : prev.sensors,
    fetchedAt: next.fetchedAt,
    readOnly: next.readOnly,
    forecast: next.forecast,
    personalForecast: next.personalForecast,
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
