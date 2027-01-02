import type { Tone } from './sound';

/** Las zonas de la página (glucose.ts) que pueden sonar, de menor a mayor glucosa. */
export type AlertZone = 'very-low' | 'low' | 'high' | 'very-high';
export const ALERT_ZONES: AlertZone[] = ['very-low', 'low', 'high', 'very-high'];
/** Las que miran hacia dónde va la glucosa. */
export type TrendAlert = 'forecast' | 'rate';
export type AlertId = AlertZone | TrendAlert;
const ALERTS: AlertId[] = [...ALERT_ZONES, 'forecast', 'rate'];

/** Las alarmas como las nombran el servidor y core/glucose/src/alarms.rs. */
export type AlarmKind = AlertZone | 'forecast' | 'falling' | 'rising';

/** Cómo se anuncia cada una, con qué color, y el ajuste que manda sobre ella. */
export const ALARM_INFO: Record<AlarmKind, { id: AlertId; title: string; color: string }> = {
  'very-low': { id: 'very-low', title: 'Glucosa muy baja', color: 'var(--very-low)' },
  low: { id: 'low', title: 'Glucosa baja', color: 'var(--low)' },
  forecast: { id: 'forecast', title: 'Baja en camino', color: 'var(--low)' },
  falling: { id: 'rate', title: 'Glucosa bajando rápido', color: 'var(--low)' },
  rising: { id: 'rate', title: 'Glucosa subiendo rápido', color: 'var(--high)' },
  high: { id: 'high', title: 'Glucosa alta', color: 'var(--high)' },
  'very-high': { id: 'very-high', title: 'Glucosa muy alta', color: 'var(--very-high)' },
};

export interface AlertSound {
  on: boolean;
  /** Un tono incluido o `file`, el archivo propio guardado para esta alarma. */
  tone: Tone | 'file';
  fileName?: string;
}
export interface ZoneAlert extends AlertSound {
  /** A partir de qué lectura avisa, en mg/dL. */
  limit: number;
  /** Solo «alta»: cada cuántos minutos vuelve a sonar mientras siga alta. */
  repeat?: number;
}

const GAP = 5;

/** Entre qué valores se puede mover cada límite sin que dos se crucen. */
export function limitRange(zone: AlertZone, zones: AlertSettings['zones']): { min: number; max: number } {
  const { 'very-low': veryLow, low, high, 'very-high': veryHigh } = zones;
  if (zone === 'very-low') {
    // Con «baja» y «baja en camino» apagadas, su límite no estorba: lo empuja raiseLow
    const inUse = low.on || zones.forecast.on;
    return { min: 40, max: inUse ? Math.max(veryLow.limit, low.limit - GAP) : 120 };
  }
  if (zone === 'low') return { min: Math.max(60, veryLow.limit + GAP), max: Math.max(100, veryLow.limit + GAP) };
  if (zone === 'high') return { min: 130, max: Math.max(130, Math.min(300, veryHigh.limit - GAP)) };
  return { min: Math.min(veryHigh.limit, Math.max(130, high.limit + GAP)), max: 400 };
}

/** «Baja» empieza siempre por encima de «muy baja». */
function raiseLow(zones: AlertSettings['zones']): AlertSettings['zones'] {
  const min = zones['very-low'].limit + GAP;
  return zones.low.limit >= min ? zones : { ...zones, low: { ...zones.low, limit: min } };
}

/** Cada cuánto puede repetir «alta», en minutos. */
export const HIGH_REPEATS = [30, 60, 90, 120];

/** Cuántos minutos sin lecturas admite el servidor antes de avisar (back/PUSH_API.md). */
export const STALE_RANGE = { min: 10, max: 240 };
/** Cada cuánto repite el servidor ese aviso mientras siga sin señal. */
export const STALE_REPEAT_MIN = 30;

export interface AlertSettings {
  on: boolean;
  volume: number; // 0..1
  /** Aviso de sensor sin señal: lo manda el servidor como notificación normal, sin alarma. */
  stale: { on: boolean; minutes: number };
  zones: Record<AlertZone, ZoneAlert> & Record<TrendAlert, AlertSound>;
}

/** Silenciar significa que ya atendiste lo que pasa. «Alta» descansa lo que se haya elegido. */
const SNOOZE_MIN = 15;
export const highRepeat = ({ zones }: AlertSettings) => zones.high.repeat ?? 60;
export const snoozeMin = (kind: AlarmKind, settings: AlertSettings) => (kind === 'high' ? highRepeat(settings) : SNOOZE_MIN);

const SETTINGS_KEY = 'nivela.alerts.v2';
const MEMORY_KEY = 'nivela.alerts.memory';

const DEFAULTS: AlertSettings = {
  on: false,
  volume: 1,
  stale: { on: false, minutes: 20 },
  zones: {
    'very-low': { on: true, limit: 60, tone: 'despertador' },
    low: { on: false, limit: 70, tone: 'bocina' },
    forecast: { on: false, tone: 'campana' },
    rate: { on: false, tone: 'campana' },
    // Apagada: suena al pasar de 180, y eso ocurre después de muchas comidas
    high: { on: false, limit: 180, tone: 'campana', repeat: 60 },
    'very-high': { on: true, limit: 270, tone: 'sirena' },
  },
};

function read<T>(key: string): Partial<T> {
  try {
    return (JSON.parse(localStorage.getItem(key) ?? '{}') ?? {}) as Partial<T>;
  } catch {
    return {};
  }
}
function write(key: string, value: unknown) {
  try {
    localStorage.setItem(key, JSON.stringify(value));
  } catch {
    // Sin almacenamiento: dura lo que la pestaña
  }
}

/** La versión anterior tenía cuatro zonas y tonos cortos: se conservan el encendido y los audios propios. */
function fromV1(): AlertSettings {
  type Old = { on: boolean; zones: Record<AlertZone, { on: boolean; tone: string; fileName?: string }> };
  const old = read<Old>('nivela.alerts.v1');
  const zones = { ...DEFAULTS.zones };
  for (const z of ['very-low', 'very-high'] as const) {
    const { on = true, tone, fileName } = old.zones?.[z] ?? {};
    zones[z] = { ...zones[z], on, ...(tone === 'file' && { tone, fileName }) };
  }
  return { ...DEFAULTS, on: old.on ?? false, zones };
}

export function loadSettings(): AlertSettings {
  const saved = read<AlertSettings>(SETTINGS_KEY);
  if (!saved.zones) return fromV1();
  const zones = { ...DEFAULTS.zones };
  for (const id of ALERTS) Object.assign(zones, { [id]: { ...zones[id], ...saved.zones[id] } });
  return { ...DEFAULTS, ...saved, stale: { ...DEFAULTS.stale, ...saved.stale }, zones: raiseLow(zones) };
}
export const saveSettings = (s: AlertSettings) => write(SETTINGS_KEY, s);
// En localStorage para que recargar, u otra pestaña abierta, no repita un aviso ya dado
export const loadMemory = () => read<Record<string, unknown>>(MEMORY_KEY);
export const saveMemory = (memory: Record<string, unknown>) => write(MEMORY_KEY, memory);

export function withAlert(settings: AlertSettings, id: AlertId, next: Partial<ZoneAlert>): AlertSettings {
  return { ...settings, zones: raiseLow({ ...settings.zones, [id]: { ...settings.zones[id], ...next } }) };
}

/** `AlarmRules` de core/glucose/src/alarms.rs. */
export function rulesOf(settings: AlertSettings) {
  const { zones } = settings;
  const limit = ({ on, limit }: ZoneAlert) => ({ on, limit });
  return {
    veryLow: limit(zones['very-low']),
    low: limit(zones.low),
    high: limit(zones.high),
    veryHigh: limit(zones['very-high']),
    highRepeat: highRepeat(settings),
    forecast: zones.forecast.on,
    rate: zones.rate.on,
  };
}
