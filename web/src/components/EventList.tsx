import { Pencil, Plus, Trash2 } from 'lucide-react';
import { useState } from 'react';
import type { GlucoseUnit, TreatmentEvent } from '../types';
import { eventAmount } from '../lib/events';

const SHORT = 6;
const ICON_BUTTON = 'flex h-[44px] w-[44px] items-center justify-center rounded-full';

interface EventListProps {
  events: TreatmentEvent[];
  unit: GlucoseUnit;
  /** Sin esto no se puede registrar ni borrar (demostración, Juggluco o enlace compartido). */
  onAdd?: () => void;
  onEdit?: (event: TreatmentEvent) => void;
  onDelete?: (id: string) => Promise<void>;
}

export function EventList({ events, unit, onAdd, onEdit, onDelete }: EventListProps) {
  const [all, setAll] = useState(false);
  const [asking, setAsking] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const remove = async (id: string) => {
    if (!onDelete || busy) return;
    setBusy(true);
    setError('');
    try {
      await onDelete(id);
      setAsking(null);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'No se pudo borrar.');
    }
    setBusy(false);
  };

  return (
    <>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h2 className="font-display text-2xl font-semibold tracking-tight sm:text-3xl">Eventos</h2>
        {onAdd && (
          <button type="button" onClick={onAdd} className="btn-quiet no-print flex items-center gap-2">
            <Plus aria-hidden="true" className="h-5 w-5 shrink-0" />
            Registrar
          </button>
        )}
      </div>
      {events.length === 0 ? (
        <p className="mt-4 text-base" style={{ color: 'var(--muted)' }}>
          Aún no hay comidas, insulina ni notas en los últimos 7 días.
        </p>
      ) : (
        <ul className="mt-5 space-y-5">
          {events.slice(0, all ? undefined : SHORT).map((t) => {
            const amount = eventAmount(t, unit);
            const spoken = `${t.eventType.toLowerCase()}${amount && ` de ${amount}`}, ${eventTime(t.timestamp)}`;
            return (
              <li key={t.id} className="flex gap-3.5">
                <span
                  aria-hidden="true"
                  className="mt-1.5 h-3 w-3 shrink-0 rounded-full"
                  style={{ backgroundColor: t.carbs ? 'var(--carbs)' : t.insulin ? 'var(--insulin)' : 'var(--muted)' }}
                />
                <div className="min-w-0 flex-1">
                  <div className="flex flex-wrap justify-between gap-x-3">
                    <span className="text-[1.0625rem] font-semibold">{t.eventType}</span>
                    <time className="tnum shrink-0 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                      {eventTime(t.timestamp)}
                    </time>
                  </div>
                  <p className="text-base [overflow-wrap:anywhere]" style={{ color: 'var(--muted)' }}>
                    {amount}
                    {t.notes && <span className="block">{t.notes}</span>}
                  </p>
                  {asking === t.id && (
                    <div className="mt-2 flex flex-wrap items-center gap-2">
                      <button type="button" autoFocus className="btn-primary" aria-disabled={busy} onClick={() => void remove(t.id)}>
                        {busy ? 'Borrando…' : 'Borrar'}
                      </button>
                      <button type="button" className="btn-quiet" onClick={() => setAsking(null)}>
                        Conservar
                      </button>
                      <p role="alert" className="w-full text-[0.9375rem] font-semibold empty:hidden">
                        {error}
                      </p>
                    </div>
                  )}
                </div>
                {asking !== t.id && (onEdit || onDelete) && (
                  <div className="no-print -my-1.5 -mr-2 flex shrink-0" style={{ color: 'var(--muted)' }}>
                    {onEdit && (
                      <button type="button" onClick={() => onEdit(t)} aria-label={`Corregir ${spoken}`} title="Corregir" className={ICON_BUTTON}>
                        <Pencil aria-hidden="true" className="h-5 w-5" />
                      </button>
                    )}
                    {onDelete && (
                      <button
                        type="button"
                        onClick={() => {
                          setError('');
                          setAsking(t.id);
                        }}
                        aria-label={`Borrar ${spoken}`}
                        title="Borrar"
                        className={ICON_BUTTON}
                      >
                        <Trash2 aria-hidden="true" className="h-5 w-5" />
                      </button>
                    )}
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      )}
      {events.length > SHORT && (
        <button type="button" className="no-print mt-4 min-h-11 font-semibold underline" aria-expanded={all} onClick={() => setAll(!all)}>
          {all ? 'Ver menos' : `Ver los ${events.length}`}
        </button>
      )}
    </>
  );
}

function eventTime(ts: number): string {
  const d = new Date(ts);
  const time = d.toLocaleTimeString('es-MX', { hour: '2-digit', minute: '2-digit', hour12: false });
  if (d.toDateString() === new Date().toDateString()) return time;
  return `${d.toLocaleDateString('es-MX', { weekday: 'short' })} ${time}`;
}
