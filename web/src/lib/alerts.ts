import type { GlucosePoint } from '../types';
import type { Tone } from './sound';

/** Las zonas de la página (glucose.ts) que pueden sonar, de menor a mayor glucosa. */
export type AlertZone = 'very-low' | 'high' | 'very-high';
export const ALERT_ZONES: AlertZone[] = ['very-low', 'high', 'very-high'];

export interface ZoneAlert {
  on: boolean;
  /** A partir de qué lectura avisa, en mg/dL. */
  limit: number;
  /** Un tono incluido o `file`, el archivo propio guardado para esta zona. */
  tone: Tone | 'file';
  fileName?: string;
  /** Solo «alta»: cada cuántos minutos vuelve a sonar mientras siga alta. */
  repeat?: number;
}

/** Entre qué valores se puede mover cada límite. «Alta» se queda siempre por debajo de «muy alta». */
export function limitRange(zone: AlertZone, zones: AlertSettings['zones']): { min: number; max: number } {
  if (zone === 'very-low') return { min: 40, max: 120 };
  if (zone === 'high') return { min: 130, max: Math.max(130, Math.min(300, zones['very-high'].limit - 5)) };
  return { min: Math.min(zones['very-high'].limit, Math.max(130, zones.high.limit + 5)), max: 400 };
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
const REPEAT_MIN = { 'very-low': 5, 'very-high': 30 };
export const repeatMin = (zone: AlertZone, { zones }: AlertSettings): number =>
  zone === 'high' ? (zones.high.repeat ?? 60) : REPEAT_MIN[zone];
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
    // Apagada: suena al pasar de 180, y eso ocurre después de muchas comidas
    high: { on: false, limit: 180, tone: 'campana', repeat: 60 },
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
  const { 'very-low': low, high, 'very-high': veryHigh } = settings.zones;
  // Con «muy alta» apagada, «alta» cubre también lo que pase de ese límite
  const zone: AlertZone | null =
    mgdl < low.limit ? 'very-low' : veryHigh.on && mgdl > veryHigh.limit ? 'very-high' : high.on && mgdl > high.limit ? 'high' : null;
  if (!zone) {
    const settled = state.zone && (state.zone === 'very-low' ? mgdl >= low.limit + MARGIN : mgdl <= settings.zones[state.zone].limit - MARGIN);
    return { state: settled ? IDLE : state, fire: null };
  }
  if (!settings.zones[zone].on) return { state, fire: null };
  const repeat = repeatMin(zone, settings) * MIN;
  if (zone === 'high') {
    // Al volver de «muy alta» no hay nada nuevo que decir: solo empieza a contar su intervalo
    if (state.zone === 'very-high') {
      return { state: mgdl > veryHigh.limit - MARGIN ? state : { zone, nextAt: now + repeat }, fire: null };
    }
    // Ya va bajando: no hace falta avisar
    if (latest.direction.endsWith('Down')) return { state: state.zone === 'high' ? state : IDLE, fire: null };
  }
  // Pasar de un extremo al otro avisa siempre, aunque el anterior esté pospuesto
  if (zone === state.zone && now < state.nextAt) return { state, fire: null };
  // El intervalo de «alta» se cuenta desde que empezó a sonar; el de las otras, desde que calla
  return { state: { zone, nextAt: now + repeat + (zone === 'high' ? 0 : RING_MIN * MIN) }, fire: zone };
}

/** Al detener la alarma, el descanso empieza a contar desde ese momento. */
export const pauseFor = (state: AlertState, minutes: number, now: number): AlertState =>
  state.zone ? { ...state, nextAt: now + minutes * MIN } : state;
