import { useEffect, useRef, useState } from 'react';
import { ArrowRight, X } from 'lucide-react';
import type { GlucosePoint, GlucoseUnit } from '../types';
import { SNOOZE_MIN } from '../lib/alerts';
import { formatAge, formatDelta, getGlucoseZone, getTrendMeta, getZoneColorVar, getZoneLabel } from '../lib/glucose';
import type { Alerts } from '../lib/useAlerts';
import { useWakeLock } from '../lib/useWakeLock';
import { Count } from './Count';

const STALE_MS = 15 * 60_000;
const AWAKE_MS = 5000;

interface BedsideProps {
  latest: GlucosePoint | null;
  now: number;
  unit: GlucoseUnit;
  alerts: Alerts;
  demo: boolean;
  /** La página no logra leer el servidor. */
  offline: boolean;
  onClose: () => void;
}

/** Pantalla de noche: la lectura, la hora y, si suena la alarma, un botón que se acierta medio dormido. */
export function Bedside({ latest, now, unit, alerts, demo, offline, onClose }: BedsideProps) {
  const ref = useRef<HTMLDialogElement | null>(null);
  const [awake, setAwake] = useState(true);
  const screenOn = useWakeLock();
  const { ringing, settings } = alerts;

  useEffect(() => {
    if (!ref.current?.open) ref.current?.showModal();
    const meta = document.querySelector('meta[name="theme-color"]');
    const color = meta?.getAttribute('content');
    meta?.setAttribute('content', '#02040f');
    return () => {
      if (color) meta?.setAttribute('content', color);
    };
  }, []);

  // Sin actividad se atenúan los controles y se esconde el puntero
  useEffect(() => {
    let timer = 0;
    const wake = () => {
      setAwake(true);
      window.clearTimeout(timer);
      timer = window.setTimeout(() => setAwake(false), AWAKE_MS);
    };
    wake();
    const events = ['pointermove', 'pointerdown', 'keydown'] as const;
    events.forEach((e) => window.addEventListener(e, wake));
    return () => {
      window.clearTimeout(timer);
      events.forEach((e) => window.removeEventListener(e, wake));
    };
  }, []);

  const stale = !latest || now - latest.timestamp > STALE_MS;
  const zone = latest ? getGlucoseZone(latest.mgdl) : 'in-range';
  const trend = getTrendMeta(latest?.direction ?? 'NONE');
  const clock = new Date(now).toLocaleTimeString('es-MX', { hour: '2-digit', minute: '2-digit', hour12: false });

  const warnings = [
    demo && 'Datos de demostración: la alarma no suena sola.',
    !demo && !settings.on && 'Las alarmas están apagadas: no sonará ninguna.',
    !demo && offline && 'Sin conexión con el servidor.',
    alerts.soundFailed && 'El navegador no dejó sonar la alarma.',
    !screenOn && 'La pantalla puede apagarse: aquí el navegador no deja mantenerla encendida.',
  ].filter(Boolean);

  // Se mueve unos píxeles cada minuto para no marcar una pantalla OLED
  const minute = Math.floor(now / 60_000);
  const drift = `${((minute % 5) - 2) * 3}px ${((minute % 5) - 2) * 2}px`;

  return (
    <dialog
      ref={ref}
      onClose={() => {
        if (document.fullscreenElement) void document.exitFullscreen().catch(() => undefined);
        onClose();
      }}
      aria-label="Modo mesita"
      className="bedside dark"
      data-awake={awake || Boolean(ringing)}
      data-ringing={Boolean(ringing)}
    >
      <button type="button" onClick={() => ref.current?.close()} className="bedside-exit">
        <X aria-hidden="true" className="h-6 w-6" />
        Salir
      </button>

      <div className="bedside-main" style={{ translate: drift }}>
        <time className="bedside-clock font-display tnum">{clock}</time>
        <p
          className="bedside-reading font-display"
          style={{ color: stale || zone === 'in-range' ? undefined : getZoneColorVar(zone), opacity: stale ? 0.45 : 1 }}
        >
          {latest ? <Count mgdl={latest.mgdl} unit={unit} /> : '--'}
        </p>
        <p className="bedside-state font-display">
          {!stale && trend.symbol !== '·' && (
            <ArrowRight aria-hidden="true" className="turn" strokeWidth={3} style={{ transform: `rotate(${trend.angleDeg}deg)` }} />
          )}
          <span role="status">
            {!latest ? 'Esperando lecturas' : stale ? 'Sin señal' : `${getZoneLabel(zone)}, ${trend.label.toLowerCase()}`}
          </span>
        </p>
        {latest && (
          <p className="bedside-age">
            {stale ? `Última lectura ${formatAge(latest.timestamp, now)}` : `${formatDelta(latest.deltaMgdl, unit)}, ${formatAge(latest.timestamp, now)}`}
          </p>
        )}
      </div>

      {ringing ? (
        <div role="alert" className="bedside-alarm">
          <span className="sr-only">{ringing.title}</span>
          <button type="button" className="bedside-stop font-display" onClick={alerts.stop}>
            Detener
          </button>
          {!ringing.test && ringing.zone !== 'high' && (
            <button type="button" className="bedside-snooze" onClick={alerts.snooze}>
              Posponer {SNOOZE_MIN} min
            </button>
          )}
        </div>
      ) : (
        warnings.length > 0 && (
          <ul className="bedside-notes">
            {warnings.map((w) => (
              <li key={String(w)}>{w}</li>
            ))}
          </ul>
        )
      )}
    </dialog>
  );
}
