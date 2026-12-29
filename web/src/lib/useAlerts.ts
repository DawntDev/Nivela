import { useCallback, useEffect, useRef, useState } from 'react';
import type { GlucosePoint, GlucoseUnit } from '../types';
import {
  evaluate,
  IDLE,
  loadSettings,
  loadState,
  pauseFor,
  REPEAT_MIN,
  RING_MIN,
  saveSettings,
  saveState,
  SNOOZE_MIN,
  type AlertSettings,
  type AlertZone,
} from './alerts';
import { formatAge, formatDelta, formatGlucose, getTrendMeta, getZoneLabel } from './glucose';
import { askPermission, clearNotifications, notifyStatus, prepareNotifications, showNotification } from './notify';
import { isAudioReady, playSound, PREVIEW_SECONDS, stopSound, unlockAudio, type Tone } from './sound';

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
}

export function useAlerts({ latest, now, unit, demo }: Input) {
  const [settings, setSettings] = useState(loadSettings);
  const [permission, setPermission] = useState(notifyStatus);
  const [audioReady, setAudioReady] = useState(isAudioReady);
  const [soundFailed, setSoundFailed] = useState(false);
  const [ringing, setRinging] = useState<Ringing | null>(null);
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
      if (ringing && !ringing.test) saveState(pauseFor(loadState(), minutes ?? REPEAT_MIN[ringing.zone], Date.now()));
      silence();
    },
    [ringing, silence]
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
    if (state === IDLE && before.zone) silence(); // de vuelta entre los dos límites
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
  }, [silence, update]);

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
    settings, update, permission, ringing, soundFailed, stop, snooze, enable, disable, listen, test,
    needsTouch: settings.on && !demo && !audioReady,
  };
}
export type Alerts = ReturnType<typeof useAlerts>;
