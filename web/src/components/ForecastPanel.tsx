import { useState } from 'react';
import { setPersonalForecast, UnauthorizedError, type Source } from '../lib/nivela';

interface Props {
  source: Source;
  on: boolean;
  onChanged: () => Promise<void>;
  onLocked: () => void;
}

/** El mismo ajuste que «Predicción con tu historial» en la app: cambiarlo en un sitio lo cambia en los dos. */
export function ForecastPanel({ source, on, onChanged, onLocked }: Props) {
  /** Lo que se acaba de pedir, hasta que el servidor lo confirma. */
  const [asked, setAsked] = useState<boolean | null>(null);
  const [error, setError] = useState('');

  const change = async (next: boolean) => {
    setAsked(next);
    setError('');
    try {
      await setPersonalForecast(source, next);
      await onChanged();
    } catch (e) {
      if (e instanceof UnauthorizedError) onLocked();
      setError(e instanceof Error ? e.message : 'Algo falló. Inténtalo de nuevo.');
    }
    setAsked(null);
  };

  return (
    <section aria-labelledby="forecast-title" className="mt-10">
      <h2 id="forecast-title" className="font-display text-2xl font-semibold tracking-tight">
        Predicción
      </h2>
      <label
        className="mt-4 flex min-h-11 cursor-pointer items-center gap-4 rounded-3xl px-[18px] py-3.5"
        style={{ backgroundColor: 'var(--surface-subtle)' }}
      >
        <span className="min-w-0 flex-1">
          <span className="block text-[1.0625rem] font-semibold">Predicción con tu historial</span>
          <span id="forecast-note" className="mt-1 block text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            Aprende de tus últimos 30 días. Línea a 1 hora y margen hasta 2. Cambia también en tu teléfono.
          </span>
        </span>
        <input
          type="checkbox"
          checked={asked ?? on}
          disabled={asked !== null}
          onChange={(e) => void change(e.target.checked)}
          aria-describedby="forecast-note"
          className="h-6 w-6 shrink-0"
          style={{ accentColor: 'var(--accent)' }}
        />
      </label>
      {error && (
        <p role="alert" className="mt-3 text-[0.9375rem] font-medium">
          {error}
        </p>
      )}
    </section>
  );
}
