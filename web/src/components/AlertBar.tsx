import { Bell } from 'lucide-react';
import { ALARM_INFO } from '../lib/alerts';
import type { Alerts } from '../lib/useAlerts';

/** Aviso dentro de la página: vale por sí solo cuando el navegador no deja notificar. */
export function AlertBar({ alerts }: { alerts: Alerts }) {
  const { ringing, needsTouch, settings, broken } = alerts;
  return (
    <div role="region" aria-label="Alarmas" className="no-print pointer-events-none fixed inset-x-0 bottom-0 z-20 flex justify-center p-3 sm:p-5">
      <div role="alert" className="w-full max-w-xl">
        {ringing ? (
          <div key={ringing.title} className="alert-bar reveal">
            <p className="flex min-w-0 flex-1 basis-52 items-center gap-3 font-semibold">
              <span className="h-3.5 w-3.5 shrink-0 rounded-full" style={{ backgroundColor: ALARM_INFO[ringing.kind].color }} />
              {ringing.title}
            </p>
            <button type="button" className="btn-primary" onClick={alerts.silence}>
              {alerts.silenceLabel}
            </button>
          </div>
        ) : settings.on && broken ? (
          <div className="alert-bar reveal">
            <p className="flex min-w-0 flex-1 basis-52 items-center gap-3 font-semibold">
              <Bell aria-hidden="true" className="h-5 w-5 shrink-0" />
              Las alarmas no funcionan en este navegador.
            </p>
          </div>
        ) : (
          needsTouch && (
            <div className="alert-bar reveal">
              <p className="flex min-w-0 flex-1 basis-52 items-center gap-3">
                <Bell aria-hidden="true" className="h-5 w-5 shrink-0" />
                El navegador no deja sonar las alarmas hasta que toques la página.
              </p>
              {/* Cualquier toque lo habilita; el botón solo lo hace evidente */}
              <button type="button" className="btn-primary">
                Activar sonido
              </button>
            </div>
          )
        )}
      </div>
    </div>
  );
}
