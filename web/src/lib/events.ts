import type { GlucoseUnit, TreatmentEvent } from '../types';
import { formatGlucose, MGDL_PER_MMOL } from './glucose';

export type EventKind = 'meal' | 'insulin' | 'exercise' | 'glucose' | 'note';

/** Quién lo anotó. */
export const ENTERED_BY = 'Nivela Web';
/** La página muestra los últimos 7 días: lo anterior no se vería al registrarlo. */
export const MAX_AGE_MS = 7 * 24 * 3600_000;

export interface KindInfo {
  name: string;
  /** Nombre estándar de Nightscout, para que otras apps reconozcan el evento. */
  eventType: string;
  field?: 'carbs' | 'insulin' | 'duration' | 'glucose';
  label?: string;
  unit?: string;
  min: number;
  max: number;
  decimals: number;
}

export const KINDS: Record<EventKind, KindInfo> = {
  meal: { name: 'Comida', eventType: 'Carb Correction', field: 'carbs', label: 'Carbohidratos', unit: 'g', min: 1, max: 300, decimals: 1 },
  insulin: { name: 'Insulina', eventType: 'Correction Bolus', field: 'insulin', label: 'Dosis que te pusiste', unit: 'U', min: 0.05, max: 100, decimals: 2 },
  exercise: { name: 'Ejercicio', eventType: 'Exercise', field: 'duration', label: 'Duración', unit: 'min', min: 1, max: 600, decimals: 0 },
  glucose: { name: 'Glucosa capilar', eventType: 'BG Check', field: 'glucose', label: 'Lo que marcó el glucómetro', unit: 'mg/dL', min: 20, max: 600, decimals: 0 },
  note: { name: 'Nota', eventType: 'Note', min: 0, max: 0, decimals: 0 },
};

/** La glucosa capilar se escribe en la unidad de la página y se guarda en mg/dL. */
export function kindFor(kind: EventKind, unit: GlucoseUnit): KindInfo {
  const info = KINDS[kind];
  return kind === 'glucose' && unit === 'mmol/L' ? { ...info, unit, min: 1.1, max: 33.3, decimals: 1 } : info;
}
export const toMgdl = (value: number, unit: GlucoseUnit) => (unit === 'mmol/L' ? Math.round(value * MGDL_PER_MMOL) : value);

const NAMES: Record<string, string> = {
  'meal bolus': 'Comida con insulina',
  'snack bolus': 'Comida con insulina',
  'bg check': 'Glucosa capilar',
  'sensor start': 'Sensor nuevo',
  'sensor change': 'Sensor nuevo',
  ...Object.fromEntries(Object.values(KINDS).map((k) => [k.eventType.toLowerCase(), k.name])),
};
/** Nombre para mostrar; los que no se conocen se dejan como llegaron. */
export const eventName = (eventType: string) => NAMES[eventType.trim().toLowerCase()] ?? eventType;

/** Qué es un registro ya guardado, con las mismas reglas que la app. */
export function kindOf(e: TreatmentEvent): EventKind {
  if (e.carbs) return 'meal';
  if (e.insulin) return 'insulin';
  if (e.glucose) return 'glucose';
  return e.duration || e.type?.toLowerCase().includes('exercise') ? 'exercise' : 'note';
}

/** Acepta coma o punto decimal. NaN si no es un número. */
export const parseNumber = (text: string) => (/^\d+([.,]\d+)?$/.test(text.trim()) ? Number(text.trim().replace(',', '.')) : NaN);

/** «45 g, 4 U», sin nombre ni nota. */
export function eventAmount(e: TreatmentEvent, unit: GlucoseUnit): string {
  return [
    e.carbs && `${e.carbs}\u00a0g`,
    e.insulin && `${e.insulin}\u00a0U`,
    e.duration && `${e.duration}\u00a0min`,
    e.glucose && `${formatGlucose(e.glucose, unit)}\u00a0${unit}`,
  ]
    .filter(Boolean)
    .join(', ');
}
