import { Droplet, Footprints, StickyNote, Syringe, Utensils, type LucideIcon } from 'lucide-react';
import { useRef, useState, type FormEvent } from 'react';
import type { GlucoseUnit } from '../types';
import { KINDS, kindFor, MAX_AGE_MS, parseNumber, toMgdl, type EventKind } from '../lib/events';
import { saveEvent, UnauthorizedError, type Source } from '../lib/nivela';
import { Dialog } from './Dialog';
import { SecretField } from './SecretField';

export const KIND_ICON: Record<EventKind, LucideIcon> = {
  meal: Utensils,
  insulin: Syringe,
  exercise: Footprints,
  glucose: Droplet,
  note: StickyNote,
};

interface EventFormProps {
  source: Source;
  unit: GlucoseUnit;
  /** El servidor no reconoce a este navegador: hay que pedir el secreto. */
  needsSecret: boolean;
  onSecret: (secret: string) => void;
  onSaved: () => void;
  onClose: () => void;
}

type Field = 'amount' | 'time' | 'notes' | 'secret';

/** Valor de un <input type="datetime-local">, en la hora de quien mira. */
const localValue = (ts: number) => new Date(ts - new Date(ts).getTimezoneOffset() * 60_000).toISOString().slice(0, 16);

export function EventForm({ source, unit, needsSecret, onSecret, onSaved, onClose }: EventFormProps) {
  const ref = useRef<HTMLDialogElement | null>(null);
  const form = useRef<HTMLFormElement | null>(null);
  const [id] = useState(() => `web_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`);
  const [kind, setKind] = useState<EventKind>('meal');
  const [amount, setAmount] = useState('');
  const [time, setTime] = useState(() => localValue(Date.now()));
  const [notes, setNotes] = useState('');
  const [secret, setSecret] = useState('');
  const [askSecret, setAskSecret] = useState(needsSecret);
  const [errors, setErrors] = useState<Partial<Record<Field, string>>>({});
  const [failure, setFailure] = useState('');
  const [saving, setSaving] = useState(false);
  const info = kindFor(kind, unit);

  const check = (field: Field): string | undefined => {
    if (field === 'amount' && info.field) {
      const value = parseNumber(amount);
      const range = `entre ${info.min} y ${info.max} ${info.unit}`;
      if (!(value >= info.min && value <= info.max)) return `Escribe un número ${range}.`;
      if (Number(value.toFixed(info.decimals)) !== value)
        return info.decimals ? `Usa como máximo ${info.decimals} ${info.decimals === 1 ? 'decimal' : 'decimales'}.` : 'Escribe un número sin decimales.';
    }
    if (field === 'time') {
      const ts = new Date(time).getTime();
      if (!Number.isFinite(ts)) return 'Elige el día y la hora.';
      if (ts > Date.now() + 60_000) return 'Esa hora aún no llega. Elige una pasada.';
      if (ts < Date.now() - MAX_AGE_MS) return 'Solo se pueden registrar los últimos 7 días.';
    }
    if (field === 'notes' && kind === 'note' && !notes.trim()) return 'Escribe la nota.';
    if (field === 'secret' && askSecret && !secret.trim()) return 'Escribe el secreto de tu servidor.';
    return undefined;
  };
  // Al salir del campo se revisa solo si ya se escribió algo; el error se quita al corregir
  const blur = (field: Field, touched: boolean) => () => touched && setErrors((e) => ({ ...e, [field]: check(field) }));
  const clear = (field: Field) => setErrors((e) => (e[field] ? { ...e, [field]: undefined } : e));

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (saving) return;
    const found: Partial<Record<Field, string>> = {};
    for (const f of ['amount', 'time', 'notes', 'secret'] as const) found[f] = check(f);
    setErrors(found);
    setFailure('');
    const first = (['amount', 'time', 'notes', 'secret'] as const).find((f) => found[f]);
    if (first) return form.current?.querySelector<HTMLElement>(`#event-${first}`)?.focus();

    setSaving(true);
    const value = parseNumber(amount);
    try {
      await saveEvent(askSecret ? { ...source, apiSecret: secret } : source, {
        id,
        eventType: info.eventType,
        timestamp: new Date(time).getTime(),
        ...(info.field && { [info.field]: kind === 'glucose' ? toMgdl(value, unit) : value }),
        notes: notes.trim() || undefined,
      });
      if (askSecret) onSecret(secret.trim());
      onSaved();
      ref.current?.close();
    } catch (err) {
      setSaving(false);
      if (err instanceof UnauthorizedError) {
        setAskSecret(true);
        setErrors({ secret: askSecret ? err.message : 'El secreto guardado ya no sirve. Escribe el actual.' });
        requestAnimationFrame(() => form.current?.querySelector<HTMLElement>('#event-secret')?.focus());
      } else setFailure(err instanceof Error ? err.message : 'No se pudo registrar.');
    }
  };

  const describe = (field: Field) => ({
    id: `event-${field}`,
    'aria-invalid': Boolean(errors[field]),
    'aria-describedby': errors[field] ? `event-${field}-error` : undefined,
  });
  const error = (field: Field) =>
    errors[field] && (
      <p id={`event-${field}-error`} className="mt-2 text-[0.9375rem] font-semibold">
        {errors[field]}
      </p>
    );

  return (
    <Dialog ref={ref} id="event-title" title="Registrar evento" onClose={onClose}>
      <form ref={form} onSubmit={(e) => void submit(e)} noValidate aria-labelledby="event-title" className="mt-6 space-y-5">
        <fieldset className="min-w-0">
          <legend className="text-[1.0625rem] font-semibold">¿Qué quieres registrar?</legend>
          <div className="mt-2.5 flex flex-wrap gap-2">
            {(Object.keys(KINDS) as EventKind[]).map((k) => {
              const Icon = KIND_ICON[k];
              return (
                <label key={k} className="kind-option">
                  <input
                    type="radio"
                    name="kind"
                    value={k}
                    checked={kind === k}
                    onChange={() => {
                      setKind(k);
                      setAmount('');
                      setErrors({});
                    }}
                    className="sr-only"
                  />
                  <Icon aria-hidden="true" className="h-5 w-5 shrink-0" />
                  {KINDS[k].name}
                </label>
              );
            })}
          </div>
        </fieldset>

        {info.field && (
          <div>
            <label htmlFor="event-amount" className="block text-[1.0625rem] font-semibold">
              {info.label}, en {info.unit}
            </label>
            <input
              {...describe('amount')}
              key={kind}
              type="text"
              inputMode={info.decimals ? 'decimal' : 'numeric'}
              autoComplete="off"
              required
              value={amount}
              onChange={(e) => {
                setAmount(e.target.value);
                clear('amount');
              }}
              onBlur={blur('amount', amount !== '')}
              className="field font-display tnum max-w-52 text-[1.75rem]! font-semibold"
            />
            {error('amount')}
            {kind === 'glucose' && (
              <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                Queda anotada para compararla con el sensor. No lo calibra.
              </p>
            )}
          </div>
        )}

        <div>
          <label htmlFor="event-time" className="block text-[1.0625rem] font-semibold">
            Cuándo
          </label>
          <input
            {...describe('time')}
            type="datetime-local"
            required
            value={time}
            min={localValue(Date.now() - MAX_AGE_MS)}
            max={localValue(Date.now())}
            onChange={(e) => {
              setTime(e.target.value);
              clear('time');
            }}
            onBlur={blur('time', true)}
            className="field tnum"
          />
          {error('time')}
        </div>

        <div>
          <label htmlFor="event-notes" className="block text-[1.0625rem] font-semibold">
            {kind === 'note' ? 'Nota' : 'Nota, si quieres'}
          </label>
          <textarea
            {...describe('notes')}
            rows={kind === 'note' ? 3 : 2}
            maxLength={300}
            required={kind === 'note'}
            value={notes}
            onChange={(e) => {
              setNotes(e.target.value);
              clear('notes');
            }}
            className="field py-3!"
          />
          {error('notes')}
        </div>

        {askSecret && (
          <SecretField
            id="event-secret"
            value={secret}
            error={errors.secret}
            onChange={(v) => {
              setSecret(v);
              clear('secret');
            }}
          />
        )}

        <div>
          <button type="submit" className="btn-primary" aria-disabled={saving}>
            {saving ? 'Guardando…' : `Registrar ${KINDS[kind].name.toLowerCase()}`}
          </button>
          <p role="alert" className="mt-3 text-[0.9375rem] font-semibold empty:hidden">
            {failure}
          </p>
        </div>
      </form>
    </Dialog>
  );
}
