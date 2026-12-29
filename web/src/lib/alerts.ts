import type { GlucosePoint } from '../types';
import type { Tone } from './sound';

/** Solo avisan los dos extremos. Las demás zonas de la página (glucose.ts) no hacen ruido. */
export type AlertZone = 'very-low' | 'very-high';
export const ALERT_ZONES: AlertZone[] = ['very-low', 'very-high'];

export interface ZoneAlert {
  on: boolean;
  /** A partir de qué lectura avisa, en mg/dL. */
  limit: number;
  /** Un tono incluido o `file`, el archivo propio guardado para esta zona. */
  tone: Tone | 'file';
  fileName?: string;
}

/** Entre qué valores se puede mover cada límite. No se tocan, así que muy baja < muy alta siempre. */
export const LIMIT_RANGE: Record<AlertZone, { min: number; max: number }> = {
  'very-low': { min: 40, max: 120 },
  'very-high': { min: 130, max: 400 },
};

/** Cuántos minutos sin lecturas admite el servidor antes de avisar (back/PUSH_API.md). */
export const STALE_RANGE = { min: 10, max: 240 };
/** Cada cuánto repite el servidor ese aviso mientras siga sin señal. */
export const STALE_REPEAT_MIN = 30;

export interface AlertSettings {
  on: boolean;
  volume: number; // 0..1
  /** Aviso de sensor sin señal: lo manda el servidor como notificación normal, sin alarma. */
  stale: { on: boolean; minutes: number };
  zones: Record<AlertZone, ZoneAlert>;
}

export interface AlertState {
  zone: AlertZone | null;
  /** Mientras siga en la misma zona, no se repite antes de este momento. */
  nextAt: number;
}

const MIN = 60_000;
const FRESH_MS = 15 * MIN;
/** Hay que volver a entrar al rango por este margen para dar el episodio por terminado. */
const MARGIN = 5;
/** Descanso entre que la alarma calla y vuelve a sonar si la lectura sigue igual. */
export const REPEAT_MIN: Record<AlertZone, number> = { 'very-low': 5, 'very-high': 30 };
export const SNOOZE_MIN = 30;
/** La alarma suena sin parar hasta que alguien la detiene, con este tope. */
export const RING_MIN = 10;

const SETTINGS_KEY = 'nivela.alerts.v2';
const STATE_KEY = 'nivela.alerts.state';

const DEFAULTS: AlertSettings = {
  on: false,
  volume: 1,
  stale: { on: false, minutes: 20 },
  zones: {
    'very-low': { on: true, limit: 60, tone: 'despertador' },
    'very-high': { on: true, limit: 270, tone: 'sirena' },
  },
};
export const IDLE: AlertState = { zone: null, nextAt: 0 };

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
  for (const z of ALERT_ZONES) {
    const { on = true, tone, fileName } = old.zones?.[z] ?? {};
    zones[z] = { ...zones[z], on, ...(tone === 'file' && { tone, fileName }) };
  }
  return { ...DEFAULTS, on: old.on ?? false, zones };
}

export function loadSettings(): AlertSettings {
  const saved = read<AlertSettings>(SETTINGS_KEY);
  if (!saved.zones) return fromV1();
  const zones = { ...DEFAULTS.zones };
  for (const z of ALERT_ZONES) zones[z] = { ...zones[z], ...saved.zones[z] };
  return { ...DEFAULTS, ...saved, stale: { ...DEFAULTS.stale, ...saved.stale }, zones };
}
export const saveSettings = (s: AlertSettings) => write(SETTINGS_KEY, s);
// En localStorage para que recargar, u otra pestaña abierta, no repita un aviso ya dado
export function loadState(): AlertState {
  const saved = { ...IDLE, ...read<AlertState>(STATE_KEY) };
  return saved.zone && ALERT_ZONES.includes(saved.zone) ? saved : IDLE;
}
export const saveState = (s: AlertState) => write(STATE_KEY, s);

/** Decide si la última lectura merece un aviso. Función pura: recibe el estado y devuelve el siguiente. */
export function evaluate(
  latest: GlucosePoint | null,
  settings: AlertSettings,
  state: AlertState,
  now: number
): { state: AlertState; fire: AlertZone | null } {
  if (!latest || now - latest.timestamp > FRESH_MS) return { state, fire: null };
  const { mgdl } = latest;
  const low = settings.zones['very-low'];
  const high = settings.zones['very-high'];
  const zone: AlertZone | null = mgdl < low.limit ? 'very-low' : mgdl > high.limit ? 'very-high' : null;
  if (!zone) {
    const settled = state.zone === 'very-low' ? mgdl >= low.limit + MARGIN : mgdl <= high.limit - MARGIN;
    return { state: state.zone && settled ? IDLE : state, fire: null };
  }
  if (!settings.zones[zone].on) return { state, fire: null };
  // Pasar de un extremo al otro avisa siempre, aunque el anterior esté pospuesto
  if (zone === state.zone && now < state.nextAt) return { state, fire: null };
  return { state: { zone, nextAt: now + (RING_MIN + REPEAT_MIN[zone]) * MIN }, fire: zone };
}

/** Al detener la alarma, el descanso empieza a contar desde ese momento. */
export const pauseFor = (state: AlertState, minutes: number, now: number): AlertState =>
  state.zone ? { ...state, nextAt: now + minutes * MIN } : state;
