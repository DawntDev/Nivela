import { useMemo, useRef, useState, type CSSProperties, type KeyboardEvent, type PointerEvent } from 'react';
import type { AgpBucket, GlucosePoint, GlucoseUnit } from '../types';
import { formatDelta, formatGlucose } from '../lib/glucose';
import { useLinger, useSeen, useViewTween } from '../lib/motion';
import { useWidth } from '../lib/useWidth';

interface AgpChartProps {
  points: GlucosePoint[];
  buckets: AgpBucket[];
  unit: GlucoseUnit;
  lowLimit: number;
  highLimit: number;
  now: number;
  /** Solo el dibujo, a este ancho si se indica: para el reporte y su versión impresa. */
  still?: boolean;
  width?: number;
}

const STEP_MS = 10 * 60_000;
const GAP_MS = 30 * 60_000;
const clock = (h: number) => `${String(h % 24).padStart(2, '0')}:00`;
const fractionalHour = (ts: number) => {
  const d = new Date(ts);
  return d.getHours() + d.getMinutes() / 60;
};

interface Day {
  key: string;
  name: string;
  points: GlucosePoint[];
}

/** Los días con lecturas, del más reciente al más antiguo. */
function splitDays(points: GlucosePoint[], now: number): Day[] {
  const byDay = new Map<string, GlucosePoint[]>();
  for (const p of points) {
    const key = new Date(p.timestamp).toDateString();
    const list = byDay.get(key);
    if (list) list.push(p);
    else byDay.set(key, [p]);
  }
  const today = new Date(now);
  const yesterday = new Date(now);
  yesterday.setDate(today.getDate() - 1);
  return [...byDay]
    .reverse()
    .slice(0, 7)
    .map(([key, list]) => ({
      key,
      name:
        key === today.toDateString()
          ? 'Hoy'
          : key === yesterday.toDateString()
            ? 'Ayer'
            : new Date(list[0].timestamp).toLocaleDateString('es-MX', { weekday: 'short', day: 'numeric' }),
      points: list,
    }));
}

export function AgpChart({ points, buckets, unit, lowLimit, highLimit, now, still, width }: AgpChartProps) {
  const [ref, measured, textScale] = useWidth<HTMLDivElement>(600);
  const W = width ?? measured;
  const scale = width ? 1 : textScale;
  const seen = useSeen(ref) || Boolean(still);
  const [pinned, setPinned] = useState<number | null>(null);
  const [hover, setHover] = useState<number | null>(null);
  const [dayKey, setDayKey] = useState<string | null>(null);
  const [byKeyboard, setByKeyboard] = useState(false);
  const touching = useRef(false);

  const today = new Date(now).toDateString();
  const days = useMemo(() => splitDays(points, now), [points, today]);
  const day = days.find((d) => d.key === dayKey) ?? null;

  const inRange = useMemo(() => {
    const hits = new Array<number>(24).fill(0);
    for (const p of points) {
      if (p.mgdl >= lowLimit && p.mgdl <= highLimit) hits[new Date(p.timestamp).getHours()]++;
    }
    return hits;
  }, [points, lowLimit, highLimit]);

  const populated = buckets.filter((b) => b.count > 0);
  const values = day?.points.map((p) => p.mgdl) ?? [];
  const yMinTarget = Math.min(50, ...populated.map((b) => b.p10 - 5), ...values.map((v) => v - 5));
  const yMaxTarget = Math.max(220, highLimit + 40, ...populated.map((b) => b.p90 + 15), ...values.map((v) => v + 10));
  const { view } = useViewTween([0, 23, yMinTarget, yMaxTarget], populated.length >= 3);
  const [, , yMin, yMax] = view;
  const fmt = (v: number) => formatGlucose(v, unit);

  const hour = hover ?? pinned;
  const bucket = hour === null ? null : buckets[hour];
  const dayAt = (h: number) => {
    const list = day?.points.filter((p) => new Date(p.timestamp).getHours() === h) ?? [];
    return list.length ? list.reduce((sum, p) => sum + p.mgdl, 0) / list.length : null;
  };
  const dayValue = hour === null ? null : dayAt(hour);
  const compare = (median: number) => {
    if (!day || hour === null) return '';
    if (dayValue === null) return `${day.name}: sin lecturas a esta hora.`;
    const diff = Math.round(dayValue) - Math.round(median);
    return `${day.name}: ${fmt(dayValue)}, ${
      diff === 0 ? 'igual que lo habitual' : `${formatDelta(Math.abs(diff), unit).replace('+', '')} ${diff > 0 ? 'más' : 'menos'} que lo habitual`
    }.`;
  };
  const detail = bucket?.count
    ? `La mitad de las veces, entre ${fmt(bucket.p25)} y ${fmt(bucket.p75)}. En rango, el ${Math.round((inRange[bucket.hour] / bucket.count) * 100)} %.`
    : 'Sin lecturas a esta hora.';

  const readout = useLinger(
    populated.length >= 3 && bucket
      ? {
          hour: bucket.hour,
          count: bucket.count,
          p50: bucket.p50,
          detail,
          comparison: day && bucket.count > 0 ? compare(bucket.p50) : null,
        }
      : null
  );
  const pointer = useLinger(populated.length >= 3 ? hour : null);
  const shownHour = pointer.shown;
  const shownBucket = shownHour === null ? null : buckets[shownHour];
  const shownDayValue = shownHour === null ? null : dayAt(shownHour);

  if (populated.length < 3) {
    return (
      <div ref={ref} className="flex min-h-[200px] items-center text-base" style={{ color: 'var(--muted)' }}>
        Tu patrón aparecerá aquí cuando haya lecturas de más horas del día.
      </div>
    );
  }

  const PAD = { top: 14, right: 10, bottom: 32 * scale, left: 12 + 32 * scale };
  const H = width ? 250 : W > 520 ? 400 : 280;
  const innerW = W - PAD.left - PAD.right;
  const innerH = H - PAD.top - PAD.bottom;
  const xOf = (hour: number) => PAD.left + (hour / 23) * innerW;
  const yOf = (mgdl: number) => PAD.top + (1 - (mgdl - yMin) / Math.max(1, yMax - yMin)) * innerH;

  const makeArea = (upperKey: 'p90' | 'p75', lowerKey: 'p10' | 'p25') => {
    const topPts = populated.map((b) => `${xOf(b.hour).toFixed(1)},${yOf(b[upperKey]).toFixed(1)}`);
    const botPts = [...populated].reverse().map((b) => `${xOf(b.hour).toFixed(1)},${yOf(b[lowerKey]).toFixed(1)}`);
    return `M ${topPts.join(' L ')} L ${botPts.join(' L ')} Z`;
  };
  const medianLine = populated
    .map((b, i) => `${i === 0 ? 'M' : 'L'} ${xOf(b.hour).toFixed(1)},${yOf(b.p50).toFixed(1)}`)
    .join(' ');

  // Cada columna resume una hora completa, así que las 15:30 caen en el centro de «15:00»
  let dayLine = '';
  let previous = -Infinity;
  for (const p of day?.points ?? []) {
    if (p.timestamp - previous < STEP_MS) continue;
    const command = p.timestamp - previous > GAP_MS ? 'M' : 'L';
    dayLine += `${command}${xOf(fractionalHour(p.timestamp) - 0.5).toFixed(1)},${yOf(p.mgdl).toFixed(1)}`;
    previous = p.timestamp;
  }

  const highest = populated.reduce((a, b) => (b.p50 > a.p50 ? b : a));
  const lowest = populated.reduce((a, b) => (b.p50 < a.p50 ? b : a));

  const hourAt = (e: PointerEvent<HTMLDivElement>) => {
    const px = e.clientX - e.currentTarget.getBoundingClientRect().left;
    return Math.min(23, Math.max(0, Math.round(((px - PAD.left) / innerW) * 23)));
  };
  const onDown = (e: PointerEvent<HTMLDivElement>) => {
    setByKeyboard(false);
    const h = hourAt(e);
    if (e.pointerType === 'mouse') setPinned(pinned === h ? null : h);
    else {
      touching.current = true;
      setPinned(h);
    }
  };
  const onMove = (e: PointerEvent<HTMLDivElement>) => {
    if (e.pointerType === 'mouse') {
      setByKeyboard(false);
      setHover(hourAt(e));
    } else if (touching.current) setPinned(hourAt(e));
  };
  const onEnd = () => {
    touching.current = false;
    setHover(null);
  };
  const onKey = (e: KeyboardEvent) => {
    const from = pinned ?? new Date(now).getHours();
    const next: Record<string, number | null> = {
      ArrowRight: pinned === null ? from : Math.min(23, from + 1),
      ArrowLeft: pinned === null ? from : Math.max(0, from - 1),
      Home: 0,
      End: 23,
      Escape: null,
    };
    if (!(e.key in next)) return;
    e.preventDefault();
    setByKeyboard(true);
    setHover(null);
    setPinned(next[e.key]);
  };

  const yTicks = [...new Set([lowLimit, highLimit, 240])].filter((v) => v <= yMax);
  const xHours = W > 520 * scale ? [0, 6, 12, 18, 23] : scale > 1.4 ? (W < 280 ? [0, 23] : [0, 12]) : [0, 8, 16];
  const limits = [lowLimit, highLimit];
  const glide = byKeyboard ? undefined : 'glide';
  const mark = (name: string) => `pattern-mark ${seen ? name : ''}`;
  const chip = 'min-h-11 max-w-full rounded-full px-4 text-[0.9375rem] font-semibold';

  return (
    <div>
      {!still && (
      <>
      <div className="no-print mb-5 flex flex-wrap items-center gap-2" role="group" aria-label="Comparar un día con tu patrón">
        <span className="w-full text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
          Compara un día con lo habitual
        </span>
        {days.map((d) => {
          const on = d.key === day?.key;
          return (
            <button
              key={d.key}
              type="button"
              aria-pressed={on}
              onClick={() => setDayKey(on ? null : d.key)}
              className={chip}
              style={on ? { backgroundColor: 'var(--ink)', color: 'var(--surface)' } : { backgroundColor: 'var(--surface-subtle)' }}
            >
              {d.name}
            </button>
          );
        })}
      </div>

      <div className="no-print flex min-h-[9.5rem] items-start sm:min-h-[6rem]">
        {readout.shown ? (
          <div
            className="reveal flex w-full min-w-0 flex-wrap items-center gap-x-5 gap-y-1"
            data-open={readout.open}
            inert={!readout.open}
          >
            <span className="font-display tnum text-3xl font-bold sm:text-4xl">
              {readout.shown.count ? fmt(readout.shown.p50) : '--'}
            </span>
            <div className="min-w-0 flex-1 basis-56">
              <p className="font-semibold">
                Lo habitual de {clock(readout.shown.hour)} a {clock(readout.shown.hour + 1)}
              </p>
              <p className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                {readout.shown.detail}
              </p>
              {readout.shown.comparison && <p className="text-[0.9375rem] font-semibold">{readout.shown.comparison}</p>}
            </div>
          </div>
        ) : (
          <div className="swap flex flex-wrap items-center gap-2">
            <p className="w-full text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
              Recorre las horas para ver qué suele pasar en cada una.
            </p>
            {[
              { b: highest, name: 'Más alta' },
              { b: lowest, name: 'Más baja' },
            ].map(({ b, name }) => (
              <button
                key={name}
                type="button"
                className={chip}
                style={{ backgroundColor: 'var(--surface-subtle)' }}
                onClick={() => {
                  setByKeyboard(false);
                  setPinned(b.hour);
                }}
              >
                {name}: {clock(b.hour)}
              </button>
            ))}
          </div>
        )}
      </div>
      </>
      )}

      <div ref={ref} className="relative">
        <svg
          width={W}
          height={H}
          className="pattern block"
          data-seen={seen ? '' : undefined}
          role="img"
          aria-label={`Patrón de glucosa por hora del día. Hora más alta, ${clock(highest.hour)}, con ${fmt(highest.p50)}; más baja, ${clock(lowest.hour)}, con ${fmt(lowest.p50)} ${unit}`}
        >
          <clipPath id="pattern-area">
            <rect x={PAD.left} y={0} width={innerW} height={H - PAD.bottom + 4} />
          </clipPath>
          <rect
            x={PAD.left}
            y={yOf(highLimit)}
            width={innerW}
            height={Math.max(0, yOf(lowLimit) - yOf(highLimit))}
            fill="var(--band-fill)"
          />
          {shownHour !== null && (
            <g className="reveal-fade" data-open={pointer.open}>
              <g className={glide} style={{ transform: `translate(${xOf(shownHour)}px, 0)` }}>
                <rect
                  x={-innerW / 46}
                  y={PAD.top}
                  width={innerW / 23}
                  height={innerH}
                  rx={6}
                  fill="var(--ink)"
                  fillOpacity={0.1}
                />
              </g>
            </g>
          )}

          {yTicks.map((v) => (
            <g key={v}>
              <line
                x1={PAD.left}
                x2={W - PAD.right}
                y1={yOf(v)}
                y2={yOf(v)}
                stroke="var(--grid-line)"
                strokeDasharray={limits.includes(v) ? '4 4' : undefined}
              />
              <text x={PAD.left - 8} y={yOf(v) + 4.5} textAnchor="end" className="tnum" fill="var(--muted)" fontSize={13 * scale}>
                {fmt(v)}
              </text>
            </g>
          ))}
          {xHours.map((h) => (
            <text
              key={h}
              x={xOf(h)}
              y={H - 8}
              textAnchor={h === 0 ? 'start' : h === 23 ? 'end' : 'middle'}
              className="tnum"
              fill="var(--muted)"
              fontSize={13 * scale}
            >
              {clock(h)}
            </text>
          ))}

          <path className={mark('fade-in')} style={{ '--delay': '450ms' } as CSSProperties} d={makeArea('p90', 'p10')} fill="var(--accent)" fillOpacity={0.18} />
          <path className={mark('fade-in')} style={{ '--delay': '300ms' } as CSSProperties} d={makeArea('p75', 'p25')} fill="var(--accent)" fillOpacity={0.34} />
          <path
            className={mark('draw')}
            d={medianLine}
            fill="none"
            stroke="var(--accent)"
            strokeWidth={4}
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          {day && (
            <g clipPath="url(#pattern-area)">
              {/* El borde del color de la tarjeta la separa del patrón que cruza */}
              <g key={day.key} className="draw" fill="none" strokeLinecap="round" strokeLinejoin="round">
                <path d={dayLine} stroke="var(--surface)" strokeWidth={6} />
                <path d={dayLine} stroke="var(--ink)" strokeWidth={2.5} />
              </g>
            </g>
          )}
          {shownBucket && shownBucket.count > 0 && (
            <g className="reveal-fade" data-open={pointer.open}>
              <g className={glide} style={{ transform: `translate(${xOf(shownBucket.hour)}px, ${yOf(shownBucket.p50)}px)` }}>
                <circle r={8} fill="var(--accent)" stroke="var(--surface)" strokeWidth={3} />
              </g>
            </g>
          )}
          {shownHour !== null && shownDayValue !== null && (
            <g className="reveal-fade" data-open={pointer.open}>
              <g className={glide} style={{ transform: `translate(${xOf(shownHour)}px, ${yOf(shownDayValue)}px)` }}>
                <circle r={7} fill="var(--ink)" stroke="var(--surface)" strokeWidth={3} />
              </g>
            </g>
          )}
        </svg>
        {!still && <div
          role="slider"
          tabIndex={0}
          aria-label="Recorrer las horas del día"
          aria-valuemin={0}
          aria-valuemax={23}
          aria-valuenow={hour ?? new Date(now).getHours()}
          aria-valuetext={
            bucket
              ? `${clock(bucket.hour)}: ${bucket.count ? `${fmt(bucket.p50)} ${unit}. ` : ''}${detail} ${bucket.count ? compare(bucket.p50) : ''}`
              : 'Ninguna hora elegida'
          }
          className="no-print absolute inset-0 cursor-crosshair touch-pan-y rounded-xl select-none"
          onPointerDown={onDown}
          onPointerMove={onMove}
          onPointerUp={onEnd}
          onPointerCancel={onEnd}
          onPointerLeave={onEnd}
          onKeyDown={onKey}
        />}
      </div>
    </div>
  );
}
