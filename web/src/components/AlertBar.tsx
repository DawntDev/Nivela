import { Bell } from 'lucide-react';
import { SNOOZE_MIN } from '../lib/alerts';
import type { Alerts } from '../lib/useAlerts';

/** Aviso dentro de la página: vale por sí solo cuando el navegador no deja notificar. */
export function AlertBar({ alerts }: { alerts: Alerts }) {
  const { ringing, needsTouch } = alerts;
  return (
    <div role="region" aria-label="Alarmas" className="no-print pointer-events-none fixed inset-x-0 bottom-0 z-20 flex justify-center p-3 sm:p-5">
      <div role="alert" className="w-full max-w-xl">
        {ringing ? (
          <div key={ringing.title} className="alert-bar reveal">
            <p className="flex min-w-0 flex-1 basis-52 items-center gap-3 font-semibold">
              <span className="h-3.5 w-3.5 shrink-0 rounded-full" style={{ backgroundColor: `var(--${ringing.zone})` }} />
              {ringing.title}
            </p>
            <button type="button" className="btn-primary" onClick={alerts.stop}>
              Detener
            </button>
            {/* «Alta» ya descansa al detenerla lo que se haya elegido */}
            {!ringing.test && ringing.zone !== 'high' && (
              <button type="button" className="btn-quiet" onClick={alerts.snooze}>
                Posponer {SNOOZE_MIN} min
              </button>
            )}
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
