import { useCallback, useEffect, useRef, useState } from 'react';
import type { GlucosePoint, GlucoseUnit } from '../types';
import { loadAlertEngine, type AlertCheck, type AlertEngine } from './alertEngine';
import {
  ALARM_INFO,
  loadMemory,
  loadSettings,
  saveMemory,
  saveSettings,
  snoozeMin,
  type AlarmKind,
  type AlertId,
  type AlertSettings,
  type AlertZone,
} from './alerts';
import { formatAge, formatDelta, formatGlucose, getTrendMeta } from './glucose';
import { askPermission, clearNotifications, notifyStatus, prepareNotifications, showNotification } from './notify';
import { pushSettings, snoozePush, stopPush, syncPush, testPush, type PushAuth, type PushStatus } from './push';
import { isAudioReady, playSound, PREVIEW_SECONDS, stopSound, unlockAudio, type Tone } from './sound';

const MINUTE = 60_000;
const TEST_SECONDS = 60;

/** La que sonó y nadie ha silenciado. */
export interface Ringing {
  kind: AlarmKind;
  title: string;
  test: boolean;
  /** Cuánto suena, y si todavía lo está haciendo. */
  seconds: number;
  sounding: boolean;
}

interface Input {
  points: GlucosePoint[];
  now: number;
  unit: GlucoseUnit;
  /** En la demostración no se avisa solo; probar sí funciona. */
  demo: boolean;
  /** Credenciales del servidor que sirve esta página, o null si las lecturas vienen de otro lado. */
  server: PushAuth | null;
}

const isLow = (zone: AlertZone) => zone === 'very-low' || zone === 'low';

export function useAlerts({ points, now, unit, demo, server }: Input) {
  const [settings, setSettings] = useState(loadSettings);
  const [permission, setPermission] = useState(notifyStatus);
  const [audioReady, setAudioReady] = useState(isAudioReady);
  const [soundFailed, setSoundFailed] = useState(false);
  const [ringing, setRinging] = useState<Ringing | null>(null);
  const [pushStatus, setPushStatus] = useState<PushStatus>('off');
  const [engine, setEngine] = useState<AlertEngine | null>(null);
  /** Este navegador no puede revisar las alarmas. */
  const [broken, setBroken] = useState(false);
  const settingsRef = useRef(settings);
  settingsRef.current = settings;

  const update = useCallback((next: AlertSettings) => {
    setSettings(next);
    saveSettings(next);
  }, []);

  useEffect(() => {
    loadAlertEngine().then((ready) => setEngine(() => ready), () => setBroken(true));
  }, []);

  const sound = useCallback(async (kind: AlarmKind, seconds: number) => {
    const { zones, volume } = settingsRef.current;
    const { id } = ALARM_INFO[kind];
    const played = await playSound(zones[id].tone, id, volume, seconds);
    setAudioReady(isAudioReady());
    setSoundFailed(!played);
    return played;
  }, []);

  const ring = useCallback(
    async (kind: AlarmKind, seconds: number, title: string, body: string, test = false) => {
      setRinging({ kind, title, test, seconds, sounding: true });
      const played = await sound(kind, seconds);
      // Si el sonido propio no pudo sonar, que al menos suene el del sistema
      await showNotification(title, body, true, played);
    },
    [sound]
  );

  /** Quita la alarma de la vista, sin descanso. */
  const hush = useCallback(() => {
    stopSound();
    setRinging(null);
    void clearNotifications();
  }, []);

  /** La persona la atendió. Si lo que la causó sigue pasando, vuelve a sonar tras su descanso. */
  const silence = useCallback(() => {
    if (ringing && !ringing.test && engine) {
      saveMemory(engine.silence(settingsRef.current, loadMemory(), Date.now()));
      if (server) void snoozePush(server, ringing.kind);
    }
    hush();
  }, [ringing, engine, hush, server]);

  // Una alarma que llegó con el audio bloqueado empieza a sonar en cuanto se desbloquea
  useEffect(() => {
    if (audioReady && soundFailed && ringing?.sounding) void sound(ringing.kind, ringing.seconds);
  }, [audioReady, soundFailed, ringing, sound]);

  // Recargar o cerrar con la alarma sonando no la da por atendida
  useEffect(() => {
    if (!ringing?.sounding || ringing.test || !engine) return;
    const rearm = () => saveMemory(engine.interrupted(settingsRef.current, loadMemory(), Date.now()));
    window.addEventListener('pagehide', rearm);
    return () => window.removeEventListener('pagehide', rearm);
  }, [ringing, engine]);

  // El servidor avisa con la página cerrada: necesita saber los límites de este dispositivo
  const { on } = settings;
  const toSend = JSON.stringify(pushSettings(settings));
  useEffect(() => {
    if (!on || permission !== 'granted') return setPushStatus('off');
    if (!server) return setPushStatus('unavailable');
    let timer = 0;
    let alive = true;
    let done = 0;
    const sync = async () => {
      const status = await syncPush(settingsRef.current, unit, server);
      if (!alive) return;
      setPushStatus(status);
      // Google puede rechazar un dispositivo recién suscrito, y el servidor entonces lo borra. Volver a
      // registrarlo no cambia nada si seguía ahí, así que se repite pronto y luego de vez en cuando.
      const next = status === 'failed' ? MINUTE : [0.25 * MINUTE, MINUTE][done++] ?? 30 * MINUTE;
      if (status !== 'unavailable') timer = window.setTimeout(sync, next);
    };
    timer = window.setTimeout(sync, 700); // mientras se escribe un límite no se manda cada cifra
    return () => {
      alive = false;
      window.clearTimeout(timer);
    };
  }, [on, permission, server, unit, toSend]);

  // Si la alarma ya suena aquí, la notificación del servidor llega callada (ver sw.js)
  const sounding = Boolean(ringing?.sounding) && !soundFailed;
  useEffect(() => {
    if (!('serviceWorker' in navigator)) return;
    const answer = (e: MessageEvent<{ type?: string }>) => {
      if (e.data?.type === 'nivela-ringing') e.ports[0]?.postMessage(sounding);
    };
    navigator.serviceWorker.addEventListener('message', answer);
    navigator.serviceWorker.startMessages();
    return () => navigator.serviceWorker.removeEventListener('message', answer);
  }, [sounding]);

  // Con los avisos puestos, el primer toque en cualquier parte de la página habilita el sonido
  useEffect(() => {
    if (!settings.on) return;
    void prepareNotifications();
    if (audioReady) return;
    const unlock = () => void unlockAudio().then(setAudioReady);
    window.addEventListener('pointerdown', unlock);
    window.addEventListener('keydown', unlock);
    return () => {
      window.removeEventListener('pointerdown', unlock);
      window.removeEventListener('keydown', unlock);
    };
  }, [settings.on, audioReady]);

  // Se revisa con cada lectura y también con el reloj, para repetir si sigue fuera de rango
  useEffect(() => {
    const latest = points[points.length - 1];
    if (!settings.on || demo || !latest || !engine) return;
    const before = loadMemory();
    let result: AlertCheck;
    try {
      result = engine.check(points, settings, before, Date.now());
    } catch {
      return setBroken(true);
    }
    const { memory, fire, seconds, open, sounding, predicted } = result;
    if (JSON.stringify(memory) !== JSON.stringify(before)) saveMemory(memory);
    if (!fire) {
      if (!ringing || ringing.test) return;
      if (!open) return hush(); // ya terminó lo que la causó
      if (!sounding && ringing.sounding) {
        stopSound();
        setRinging({ ...ringing, sounding: false });
      }
      return;
    }
    const { id, title } = ALARM_INFO[fire];
    const value = (mgdl: number) => `${formatGlucose(mgdl, unit)} ${unit}`;
    const trend = getTrendMeta(latest.direction);
    const zone = settings.zones[id];
    const detail =
      fire === 'forecast' && predicted !== null ? ` En media hora, cerca de ${value(predicted)}.` : 'limit' in zone ? ` Tu límite es ${value(zone.limit)}.` : '';
    void ring(
      fire,
      seconds,
      `${title}: ${value(latest.mgdl)}`,
      `${trend.symbol === '·' ? '' : `${trend.label}. `}${formatDelta(latest.deltaMgdl, unit)}, ${formatAge(latest.timestamp)}.${detail}`
    );
  }, [settings, demo, points, unit, now, engine, ringing, ring, hush]);

  const hear = useCallback(async (tone: Tone | 'file', id: AlertId, seconds = PREVIEW_SECONDS) => {
    const played = await playSound(tone, id, settingsRef.current.volume, seconds);
    setAudioReady(isAudioReady());
    setSoundFailed(!played);
  }, []);

  const enable = useCallback(async () => {
    if (!settingsRef.current.on) {
      update({ ...settingsRef.current, on: true });
      void hear('despertador', 'very-low', 1); // confirma que se oye, mientras dura el gesto
    }
    // Aparte: Firefox deja esta promesa pendiente hasta que se responde, y puede que nunca
    setPermission(await askPermission());
  }, [update, hear]);

  const disable = useCallback(() => {
    hush();
    saveMemory({});
    update({ ...settingsRef.current, on: false });
    void stopPush(server);
  }, [hush, update, server]);

  /** `tone` permite escuchar uno recién elegido sin esperar a que se guarde. */
  const listen = useCallback((id: AlertId, tone?: Tone | 'file') => {
    void hear(tone ?? settingsRef.current.zones[id].tone, id);
  }, [hear]);

  /** Aviso completo de ejemplo, con la lectura que correspondería a esa alarma. */
  const test = useCallback(
    (id: AlertId) => {
      const { zones } = settingsRef.current;
      const kind: AlarmKind = id === 'rate' ? 'falling' : id;
      const sample = id === 'rate' ? 120 : id === 'forecast' ? zones.low.limit + 15 : zones[id].limit + (isLow(id) ? -1 : 1);
      void ring(kind, TEST_SECONDS, `Prueba. ${ALARM_INFO[kind].title}: ${formatGlucose(sample, unit)} ${unit}`, 'Así se verá cuando pase de verdad.', true);
    },
    [unit, ring]
  );

  return {
    pushStatus, testPush: () => (server ? testPush(settings, unit, server) : Promise.resolve(false)),
    settings, update, permission, ringing, soundFailed, broken, silence, hush, enable, disable, listen, test,
    /** Lo que dice el botón de la que está sonando. */
    silenceLabel: !ringing || ringing.test ? 'Detener' : `Silenciar ${snoozeMin(ringing.kind, settings)} min`,
    needsTouch: settings.on && !demo && !audioReady,
  };
}
export type Alerts = ReturnType<typeof useAlerts>;
