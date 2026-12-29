/** Alarmas: sonidos generados aquí mismo o un archivo propio guardado en este navegador. */

export type Tone = 'despertador' | 'sirena' | 'bocina' | 'campana';

/**
 * Cada alarma es un ciclo corto que se repite sin costura. `wave` da la señal en el segundo `t` del
 * ciclo; todas llevan armónicos entre 1 y 4 kHz, donde mejor rinden las bocinas de una laptop.
 */
interface Alarm {
  id: Tone;
  name: string;
  length: number;
  wave: (t: number) => number;
}
const TAU = Math.PI * 2;
/** Onda cuadrada de bordes suaves: casi toda la energía posible sin pasar del máximo. */
const square = (phase: number, edge = 5) => Math.tanh(edge * Math.sin(TAU * phase)) / Math.tanh(edge);
/** Encendido de `s` segundos con entrada y salida de 4 ms, para que no chasquee. */
const gate = (t: number, s: number) => Math.max(0, Math.min(1, t / 0.004, (s - t) / 0.004));

export const ALARMS: Alarm[] = [
  {
    id: 'despertador',
    name: 'Despertador',
    length: 1,
    // Cuatro pitidos rápidos y una pausa
    wave: (t) => {
      const k = Math.floor(t / 0.17);
      return k > 3 ? 0 : square(t * (k % 2 ? 2093 : 1568)) * gate(t - k * 0.17, 0.13);
    },
  },
  {
    id: 'sirena',
    name: 'Sirena',
    length: 2,
    // Sube y baja entre 700 y 1700 Hz; la fase es la integral de esa frecuencia, 2400 vueltas exactas
    wave: (t) => square(1200 * t - (500 / (TAU * 0.5)) * Math.sin(TAU * 0.5 * t), 4),
  },
  {
    id: 'bocina',
    name: 'Bocina',
    length: 1,
    wave: (t) => (t > 0.7 ? 0 : (0.55 * square(t * 520) + 0.45 * square(t * 660)) * gate(t, 0.7)),
  },
  {
    id: 'campana',
    name: 'Campana',
    length: 1.2,
    // Martilleo de timbre: 16 golpes por segundo sobre parciales de campana
    wave: (t) => {
      if (t > 1) return 0;
      const hit = Math.exp(-14 * ((t * 16) % 1) * 0.0625);
      const ring = Math.sin(TAU * 1320 * t) + 0.8 * Math.sin(TAU * 2637 * t) + 0.5 * Math.sin(TAU * 3560 * t);
      return Math.tanh(1.8 * ring) * hit * gate(t, 1);
    },
  },
];

const MAX_FILE_BYTES = 10 * 1024 * 1024;
/** Lo que se oye al pulsar «Escuchar»; la alarma de verdad no se corta aquí. */
export const PREVIEW_SECONDS = 4;

let ctx: AudioContext | null = null;
let playing: { gain: GainNode; source: AudioBufferSourceNode } | null = null;
/** Cada petición invalida las anteriores que aún estén cargando. */
let request = 0;

/** El navegador solo deja sonar tras un gesto: hay que llamarla desde un clic, toque o tecla. */
export async function unlockAudio(): Promise<boolean> {
  try {
    ctx ??= new AudioContext();
    if (ctx.state !== 'running') await ctx.resume();
  } catch {
    // Sin salida de audio
  }
  return isAudioReady();
}
export const isAudioReady = () => ctx?.state === 'running';

export function stopSound() {
  request++;
  silence();
}

function silence() {
  if (!ctx || !playing) return;
  const { gain, source } = playing;
  playing = null;
  gain.gain.cancelScheduledValues(ctx.currentTime);
  gain.gain.setTargetAtTime(0, ctx.currentTime, 0.02); // sin chasquido
  source.stop(ctx.currentTime + 0.12);
}

/**
 * Repite la alarma durante `seconds`, o hasta `stopSound`. Devuelve false si el navegador no deja sonar.
 * El ciclo lo repite el motor de audio, no un temporizador: en segundo plano el navegador los frena.
 */
export async function playSound(tone: Tone | 'file', zone: string, volume: number, seconds: number): Promise<boolean> {
  const turn = ++request;
  // Sin un gesto previo, resume() puede no resolverse nunca. Con él solo hay que dar tiempo a que
  // arranque la salida de audio, que en algunos equipos (bluetooth, sobre todo) tarda más de un segundo
  const patience = navigator.userActivation?.hasBeenActive === false ? 300 : 4000;
  await Promise.race([unlockAudio(), new Promise((r) => setTimeout(r, patience))]);
  if (!ctx || ctx.state !== 'running') return false;
  // Si el archivo propio ya no se puede leer, suena el despertador antes que nada
  const own = tone === 'file' ? await loadBuffer(zone) : null;
  const buffer = own ?? synth(tone === 'file' ? 'despertador' : tone);
  if (turn !== request) return true; // mientras cargaba se detuvo o se pidió otro
  silence();

  const gain = ctx.createGain();
  gain.gain.value = volume * boost(buffer);
  gain.connect(ctx.destination);
  const source = ctx.createBufferSource();
  source.buffer = buffer;
  source.loop = true;
  source.connect(gain);
  source.start();
  source.stop(ctx.currentTime + seconds);
  playing = { gain, source };
  return true;
}

function synth(tone: Tone): AudioBuffer {
  const ready = buffers.get(tone);
  if (ready) return ready;
  const { length, wave } = ALARMS.find((a) => a.id === tone) ?? ALARMS[0];
  const rate = ctx!.sampleRate;
  const buffer = ctx!.createBuffer(1, Math.round(length * rate), rate);
  const data = buffer.getChannelData(0);
  for (let i = 0; i < data.length; i++) data[i] = wave(i / rate);
  buffers.set(tone, buffer);
  return buffer;
}

/** Lleva un audio grabado bajito hasta el máximo sin distorsión. */
function boost(buffer: AudioBuffer): number {
  let peak = 0;
  for (let c = 0; c < buffer.numberOfChannels; c++) for (const v of buffer.getChannelData(c)) peak = Math.max(peak, Math.abs(v));
  return peak ? Math.min(8, 0.98 / peak) : 1;
}

// ---- Archivos propios: se quedan en IndexedDB, no se suben a ningún lado

function store<T>(mode: IDBTransactionMode, run: (s: IDBObjectStore) => IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open('nivela-sonidos', 1);
    open.onupgradeneeded = () => open.result.createObjectStore('sonidos');
    open.onerror = () => reject(open.error);
    open.onsuccess = () => {
      const db = open.result;
      const tx = db.transaction('sonidos', mode);
      const req = run(tx.objectStore('sonidos'));
      tx.oncomplete = () => {
        db.close();
        resolve(req.result);
      };
      tx.onerror = tx.onabort = () => {
        db.close();
        reject(tx.error);
      };
    };
  });
}

const buffers = new Map<string, AudioBuffer>();

async function loadBuffer(zone: string): Promise<AudioBuffer | null> {
  const ready = buffers.get(zone);
  if (ready) return ready;
  try {
    const data = await store<ArrayBuffer | undefined>('readonly', (s) => s.get(zone));
    if (!data || !ctx) return null;
    const buffer = await ctx.decodeAudioData(data);
    buffers.set(zone, buffer);
    return buffer;
  } catch {
    return null;
  }
}

/** Comprueba que el archivo de verdad suene en este navegador antes de guardarlo. */
export async function saveSoundFile(zone: string, file: File): Promise<void> {
  if (file.size > MAX_FILE_BYTES) throw new Error('Ese archivo pesa más de 10 MB. Prueba con uno más corto.');
  const data = await file.arrayBuffer();
  ctx ??= new AudioContext();
  let buffer: AudioBuffer;
  try {
    buffer = await ctx.decodeAudioData(data.slice(0)); // decodeAudioData se queda con el original
  } catch {
    throw new Error('No se pudo leer ese audio. Prueba con un MP3 o WAV.');
  }
  try {
    await store('readwrite', (s) => s.put(data, zone));
  } catch {
    throw new Error('Este navegador no dejó guardar el archivo.');
  }
  buffers.set(zone, buffer);
}
