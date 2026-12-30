import { useEffect, useState } from 'react';
import { formatAge } from '../lib/glucose';
import { listSensors, type Sensor, type Source } from '../lib/nivela';

const FRESH_MS = 15 * 60_000;
const message = (e: unknown) => (e instanceof Error ? e.message : 'Algo falló. Inténtalo de nuevo.');

/** Sensores que han mandado lecturas al servidor. */
export function SensorsPanel({ source }: { source: Source }) {
  const [sensors, setSensors] = useState<Sensor[] | null>(null);
  const [error, setError] = useState('');

  useEffect(() => {
    let alive = true;
    listSensors(source).then(
      (s) => alive && setSensors(s.sort((a, b) => b.lastSeenMs - a.lastSeenMs)),
      (e: unknown) => alive && setError(message(e))
    );
    return () => {
      alive = false;
    };
  }, [source]);

  return (
    <section aria-labelledby="sensors-title" className="mt-9">
      <h2 id="sensors-title" className="font-display text-2xl font-semibold tracking-tight">
        Sensores
      </h2>
      {error && <p className="mt-3 text-[0.9375rem] font-semibold">{error}</p>}
      {sensors?.length === 0 && (
        <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
          Ningún sensor ha mandado lecturas en los últimos 30 días.
        </p>
      )}
      <ul className="mt-4 space-y-3 empty:hidden">
        {sensors?.map((s) => (
          <SensorRow
            key={s.sensorId}
            name={s.sensorId || s.device || 'Sensor sin nombre'}
            seen={s.lastSeenMs}
            detail={`${s.activeDays < 1 ? 'Menos de 1 día' : `${s.activeDays.toFixed(1)} días`} con ${s.count.toLocaleString('es-MX')} lecturas`}
          />
        ))}
      </ul>
    </section>
  );
}

function SensorRow({ name, seen, detail }: { name: string; seen: number; detail: string }) {
  const active = Date.now() - seen < FRESH_MS;
  return (
    <li className="flex gap-3 rounded-3xl px-[18px] py-3.5" style={{ backgroundColor: 'var(--canvas)' }}>
      <span
        aria-hidden="true"
        className="mt-1.5 h-3 w-3 shrink-0 rounded-full border-2"
        style={active ? { backgroundColor: 'var(--in-range)', borderColor: 'var(--in-range)' } : { borderColor: 'var(--muted)' }}
      />
      <div className="min-w-0">
        <p className="text-[1.0625rem] font-semibold [overflow-wrap:anywhere]">{name}</p>
        <p className="text-[0.9375rem]">{active ? `Con señal, ${formatAge(seen)}` : `Última señal ${formatAge(seen)}`}</p>
        <p className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
          {detail}
        </p>
      </div>
    </li>
  );
}
