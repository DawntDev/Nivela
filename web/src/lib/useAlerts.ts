import { useCallback, useEffect, useRef, useState } from 'react';
import type { GlucosePoint, GlucoseUnit } from '../types';
import {
  evaluate,
  IDLE,
  loadSettings,
  loadState,
  pauseFor,
  repeatMin,
  RING_MIN,
  saveSettings,
  saveState,
  SNOOZE_MIN,
  type AlertSettings,
  type AlertZone,
} from './alerts';
import { formatAge, formatDelta, formatGlucose, getTrendMeta, getZoneLabel } from './glucose';
import { askPermission, clearNotifications, notifyStatus, prepareNotifications, showNotification } from './notify';
import { snoozePush, stopPush, syncPush, testPush, type PushAuth, type PushStatus } from './push';
import { isAudioReady, playSound, PREVIEW_SECONDS, stopSound, unlockAudio, type Tone } from './sound';

const MINUTE = 60_000;

export interface Ringing {
  zone: AlertZone;
  title: string;
  test: boolean;
}

interface Input {
  latest: GlucosePoint | null;
  now: number;
  unit: GlucoseUnit;
  /** En la demostración no se avisa solo; probar sí funciona. */
  demo: boolean;
  /** Credenciales del servidor que sirve esta página, o null si las lecturas vienen de otro lado. */
  server: PushAuth | null;
}

export function useAlerts({ latest, now, unit, demo, server }: Input) {
  const [settings, setSettings] = useState(loadSettings);
  const [permission, setPermission] = useState(notifyStatus);
  const [audioReady, setAudioReady] = useState(isAudioReady);
  const [soundFailed, setSoundFailed] = useState(false);
  const [ringing, setRinging] = useState<Ringing | null>(null);
  const [pushStatus, setPushStatus] = useState<PushStatus>('off');
  const settingsRef = useRef(settings);
  settingsRef.current = settings;

  const update = useCallback((next: AlertSettings) => {
    setSettings(next);
    saveSettings(next);
  }, []);

  const sound = useCallback(async (zone: AlertZone) => {
    const { zones, volume } = settingsRef.current;
    const played = await playSound(zones[zone].tone, zone, volume, RING_MIN * 60);
    setAudioReady(isAudioReady());
    setSoundFailed(!played);
    return played;
  }, []);

  const ring = useCallback(
    async (zone: AlertZone, title: string, body: string, test = false) => {
      setRinging({ zone, title, test });
      const played = await sound(zone);
      // Si el sonido propio no pudo sonar, que al menos suene el del sistema
      await showNotification(title, body, true, played);
    },
    [sound]
  );

  const silence = useCallback(() => {
    stopSound();
    setRinging(null);
    void clearNotifications();
  }, []);

  /** Calla la alarma. Si la lectura sigue igual, vuelve a sonar pasado ese descanso. */
  const pause = useCallback(
    (minutes?: number) => {
      if (ringing && !ringing.test) {
        const rest = minutes ?? repeatMin(ringing.zone, settingsRef.current);
        saveState(pauseFor(loadState(), rest, Date.now()));
        if (server) void snoozePush(server, rest);
      }
      silence();
    },
    [ringing, silence, server]
  );
  const stop = useCallback(() => pause(), [pause]);
  const snooze = useCallback(() => pause(SNOOZE_MIN), [pause]);

  // Una alarma que llegó con el audio bloqueado empieza a sonar en cuanto se desbloquea
  useEffect(() => {
    if (audioReady && soundFailed && ringing) void sound(ringing.zone);
  }, [audioReady, soundFailed, ringing, sound]);

  // Recargar o cerrar con la alarma sonando no la da por atendida
  useEffect(() => {
    if (!ringing || ringing.test) return;
    const rearm = () => saveState(pauseFor(loadState(), 0, Date.now()));
    window.addEventListener('pagehide', rearm);
    return () => window.removeEventListener('pagehide', rearm);
  }, [ringing]);

  // El servidor avisa con la página cerrada: necesita saber los límites de este dispositivo
  const { on, zones, stale } = settings;
  const low = zones['very-low'];
  const veryHigh = zones['very-high'];
  const { high } = zones;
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
  }, [on, permission, server, unit, low.on, low.limit, veryHigh.on, veryHigh.limit, high.on, high.limit, high.repeat, stale.on, stale.minutes]);

  // Si la alarma ya suena aquí, la notificación del servidor llega callada (ver sw.js)
  const sounding = ringing !== null && !soundFailed;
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
    if (!settings.on || demo || !latest) return;
    const before = loadState();
    const { state, fire } = evaluate(latest, settings, before, Date.now());
    if (state !== before) saveState(state);
    if (!fire && before.zone && state.zone !== before.zone) silence(); // ya salió de esa zona
    if (!fire) return;
    const trend = getTrendMeta(latest.direction);
    void ring(
      fire,
      `Glucosa ${getZoneLabel(fire).toLowerCase()}: ${formatGlucose(latest.mgdl, unit)} ${unit}`,
      `${trend.symbol === '·' ? '' : `${trend.label}. `}${formatDelta(latest.deltaMgdl, unit)}, ${formatAge(latest.timestamp)}. Tu límite es ${formatGlucose(settings.zones[fire].limit, unit)}.`
    );
  }, [settings, demo, latest, unit, now, ring, silence]);

  const hear = useCallback(async (tone: Tone | 'file', zone: AlertZone, seconds = PREVIEW_SECONDS) => {
    const played = await playSound(tone, zone, settingsRef.current.volume, seconds);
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
    silence();
    saveState(IDLE);
    update({ ...settingsRef.current, on: false });
    void stopPush(server);
  }, [silence, update, server]);

  /** `tone` permite escuchar uno recién elegido sin esperar a que se guarde. */
  const listen = useCallback((zone: AlertZone, tone?: Tone | 'file') => {
    void hear(tone ?? settingsRef.current.zones[zone].tone, zone);
  }, [hear]);

  /** Aviso completo de ejemplo, con la lectura que correspondería a esa zona. */
  const test = useCallback(
    (zone: AlertZone) => {
      const { limit } = settingsRef.current.zones[zone];
      const sample = zone === 'very-low' ? limit - 1 : limit + 1;
      void ring(zone, `Prueba. Glucosa ${getZoneLabel(zone).toLowerCase()}: ${formatGlucose(sample, unit)} ${unit}`, 'Así se verá cuando pase de verdad.', true);
    },
    [unit, ring]
  );

  return {
    pushStatus, testPush: () => (server ? testPush(settings, unit, server) : Promise.resolve(false)),
    settings, update, permission, ringing, soundFailed, stop, snooze, enable, disable, listen, test,
    needsTouch: settings.on && !demo && !audioReady,
  };
}
export type Alerts = ReturnType<typeof useAlerts>;
