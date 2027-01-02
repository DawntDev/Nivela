import type { GlucosePoint } from '../types';
// Dentro de la página, no en otro archivo: una descarga que falla no debe dejarte sin alarmas
import engineUrl from '../alarms.wasm?url&inline';
import { rulesOf, type AlarmKind, type AlertSettings } from './alerts';
import { bytes } from './push';

/** Lo que recuerdan las alarmas entre una lectura y la siguiente. Aquí solo se guarda. */
export type AlertMemory = Record<string, unknown>;

export interface AlertCheck {
  memory: AlertMemory;
  /** La que empieza a sonar ahora, y cuántos segundos. */
  fire: AlarmKind | null;
  seconds: number;
  /** La que sonó y nadie ha silenciado, mientras siga pasando. */
  open: AlarmKind | null;
  /** Si esa todavía debe estar sonando. */
  sounding: boolean;
  /** A dónde se proyecta en media hora, en mg/dL. */
  predicted: number | null;
}

/** core/glucose/src/web.rs: las mismas reglas del servidor y de la app. */
interface Wasm {
  memory: WebAssembly.Memory;
  input(length: number): number;
  output(): number;
  check(): number;
  silence(): number;
  interrupted(): number;
}

/** Lo que miran las reglas hacia atrás. */
const HISTORY_MS = 3 * 3600_000;

export type AlertEngine = ReturnType<typeof engineOf>;

function engineOf(wasm: Wasm) {
  const ask = (question: 'check' | 'silence' | 'interrupted', settings: AlertSettings, memory: AlertMemory, now: number, points: GlucosePoint[] = []): AlertCheck => {
    const recent = points.filter((p) => p.timestamp >= now - HISTORY_MS);
    const json = new TextEncoder().encode(
      JSON.stringify({ readings: recent.map((p) => [p.timestamp, p.mgdl, p.sensor ?? '']), rules: rulesOf(settings), memory, now })
    );
    const at = wasm.input(json.length);
    new Uint8Array(wasm.memory.buffer, at, json.length).set(json);
    const length = wasm[question]();
    // Lo guardado no se entiende, quizá de otra versión: se empieza de nuevo
    if (!length && Object.keys(memory).length) return ask(question, settings, {}, now, points);
    if (!length) throw new Error('No se pudieron revisar las alarmas.');
    return JSON.parse(new TextDecoder().decode(new Uint8Array(wasm.memory.buffer, wasm.output(), length))) as AlertCheck;
  };
  return {
    check: (points: GlucosePoint[], settings: AlertSettings, memory: AlertMemory, now: number) => ask('check', settings, memory, now, points),
    /** La persona la atendió: descansa. */
    silence: (settings: AlertSettings, memory: AlertMemory, now: number) => ask('silence', settings, memory, now).memory,
    /** Se cortó sin que nadie la atendiera: debe sonar de nuevo. */
    interrupted: (settings: AlertSettings, memory: AlertMemory, now: number) => ask('interrupted', settings, memory, now).memory,
  };
}

let loading: Promise<AlertEngine> | null = null;

export function loadAlertEngine(): Promise<AlertEngine> {
  loading ??= (async () => {
    const code = bytes(engineUrl.slice(engineUrl.indexOf(',') + 1));
    return engineOf((await WebAssembly.instantiate(code)).instance.exports as unknown as Wasm);
  })();
  return loading;
}
