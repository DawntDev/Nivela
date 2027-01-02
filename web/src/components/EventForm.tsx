import { Droplet, Footprints, StickyNote, Syringe, Utensils, type LucideIcon } from 'lucide-react';
import { useRef, useState, type FormEvent } from 'react';
import type { GlucoseUnit, TreatmentEvent } from '../types';
import { KINDS, kindFor, kindOf, MAX_AGE_MS, parseNumber, toMgdl, type EventKind, type KindInfo } from '../lib/events';
import { formatGlucose } from '../lib/glucose';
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
  /** El registro que se corrige; sin él, es uno nuevo. */
  event?: TreatmentEvent;
  source: Source;
  unit: GlucoseUnit;
  /** El servidor no reconoce a este navegador: hay que pedir el secreto. */
  needsSecret: boolean;
  onSecret: (secret: string) => void;
  onSaved: () => void;
  onClose: () => void;
}

const FIELDS = ['amount', 'insulin', 'time', 'notes', 'secret'] as const;
type Field = (typeof FIELDS)[number];

/** Valor de un <input type="datetime-local">, en la hora de quien mira. */
const localValue = (ts: number) => new Date(ts - new Date(ts).getTimezoneOffset() * 60_000).toISOString().slice(0, 16);

/** La cantidad guardada, como se escribiría. */
function amountText(e: TreatmentEvent, unit: GlucoseUnit): string {
  const field = KINDS[kindOf(e)].field;
  const value = field && e[field];
  if (!value) return '';
  return field === 'glucose' ? formatGlucose(value, unit) : String(value);
}

function checkNumber(text: string, { min, max, unit, decimals }: KindInfo): string | undefined {
  const value = parseNumber(text);
  if (!(value >= min && value <= max)) return `Escribe un número entre ${min} y ${max} ${unit}.`;
  if (Number(value.toFixed(decimals)) === value) return undefined;
  return decimals ? `Usa como máximo ${decimals} ${decimals === 1 ? 'decimal' : 'decimales'}.` : 'Escribe un número sin decimales.';
}

export function EventForm({ event, source, unit, needsSecret, onSecret, onSaved, onClose }: EventFormProps) {
  const ref = useRef<HTMLDialogElement | null>(null);
  const form = useRef<HTMLFormElement | null>(null);
  const [id] = useState(() => event?.id ?? `web_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`);
  const [kind, setKind] = useState<EventKind>(event ? kindOf(event) : 'meal');
  const [before] = useState(() => ({
    amount: event ? amountText(event, unit) : '',
    // Otras apps guardan juntas la comida y su insulina
    insulin: event?.carbs && event.insulin ? String(event.insulin) : '',
    time: localValue(event?.timestamp ?? Date.now()),
  }));
  const [amount, setAmount] = useState(before.amount);
  const [insulin, setInsulin] = useState(before.insulin);
  const [time, setTime] = useState(before.time);
  const [notes, setNotes] = useState(event?.notes ?? '');
  const [secret, setSecret] = useState('');
  const [askSecret, setAskSecret] = useState(needsSecret);
  const [errors, setErrors] = useState<Partial<Record<Field, string>>>({});
  const [failure, setFailure] = useState('');
  const [saving, setSaving] = useState(false);
  const info = kindFor(kind, unit);

  const check = (field: Field): string | undefined => {
    // Lo que ya estaba guardado vale, aunque hoy no se pudiera escribir
    if (event && field === 'amount' && amount === before.amount) return undefined;
    if (event && field === 'time' && time === before.time) return undefined;
    if (field === 'amount' && info.field) return checkNumber(amount, info);
    if (field === 'insulin' && before.insulin && insulin !== before.insulin) return checkNumber(insulin, KINDS.insulin);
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
    for (const f of FIELDS) found[f] = check(f);
    setErrors(found);
    setFailure('');
    const first = FIELDS.find((f) => found[f]);
    if (first) return form.current?.querySelector<HTMLElement>(`#event-${first}`)?.focus();

    setSaving(true);
    const value = parseNumber(amount);
    const fields: Partial<TreatmentEvent> = event
      ? { carbs: event.carbs, insulin: event.insulin, duration: event.duration, glucose: event.glucose, type: event.type, enteredBy: event.enteredBy }
      : {};
    if (info.field && !(event && amount === before.amount)) fields[info.field] = kind === 'glucose' ? toMgdl(value, unit) : value;
    if (before.insulin) fields.insulin = parseNumber(insulin);
    try {
      await saveEvent(askSecret ? { ...source, apiSecret: secret } : source, {
        id,
        eventType: info.eventType,
        ...fields,
        timestamp: event && time === before.time ? event.timestamp : new Date(time).getTime(),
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
      } else setFailure(err instanceof Error ? err.message : 'No se pudo guardar.');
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
    <Dialog ref={ref} id="event-title" title={event ? `Corregir ${KINDS[kind].name.toLowerCase()}` : 'Registrar evento'} onClose={onClose}>
      <form ref={form} onSubmit={(e) => void submit(e)} noValidate aria-labelledby="event-title" className="mt-6 space-y-5">
        {!event && <fieldset className="min-w-0">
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
        </fieldset>}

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

        {before.insulin && (
          <div>
            <label htmlFor="event-insulin" className="block text-[1.0625rem] font-semibold">
              Insulina, en U
            </label>
            <input
              {...describe('insulin')}
              type="text"
              inputMode="decimal"
              autoComplete="off"
              required
              value={insulin}
              onChange={(e) => {
                setInsulin(e.target.value);
                clear('insulin');
              }}
              onBlur={blur('insulin', insulin !== '')}
              className="field font-display tnum max-w-52 text-[1.75rem]! font-semibold"
            />
            {error('insulin')}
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
            {saving ? 'Guardando…' : event ? 'Guardar cambios' : `Registrar ${KINDS[kind].name.toLowerCase()}`}
          </button>
          <p role="alert" className="mt-3 text-[0.9375rem] font-semibold empty:hidden">
            {failure}
          </p>
        </div>
      </form>
    </Dialog>
  );
}
