import { ChevronLeft, ChevronRight, Droplet, Footprints, StickyNote, Syringe, Utensils, X } from 'lucide-react';
import { memo, useLayoutEffect, useMemo, useRef, useState, type CSSProperties, type KeyboardEvent, type PointerEvent, type ReactNode } from 'react';
import type { GlucosePoint, GlucoseUnit, TreatmentEvent } from '../types';
import { describeEffect, EFFECT_MS, nearestIndex } from '../lib/effect';
import { eventAmount } from '../lib/events';
import { FORECAST_MAX_HOURS, freshForecast, type ForecastPoint } from '../lib/forecast';
import {
  computeStats,
  formatDelta,
  formatGlucose,
  getGlucoseZone,
  getZoneLabel,
  STANDARD,
} from '../lib/glucose';
import { useLinger, useViewTween } from '../lib/motion';
import { useWidth } from '../lib/useWidth';

const MIN = 60_000;
const HOUR = 60 * MIN;
const GAP_MS = 25 * MIN;
const PERIODS = [3, 6, 12, 24, 168];

type Selection =
  | { kind: 'point'; ts: number }
  | { kind: 'range'; a: number; b: number; open: boolean }
  | { kind: 'event'; id: string }
  | null;

interface Props {
  points: GlucosePoint[];
  treatments: TreatmentEvent[];
  /** La que mandó el servidor. */
  forecast?: ForecastPoint[];
  unit: GlucoseUnit;
  low: number;
  high: number;
  hours: number;
  from: number;
  to: number;
  now: number;
  /** La vista termina en el momento actual. */
  atNow: boolean;
  onHours: (h: number) => void;
  onMove: (direction: -1 | 1) => void;
  onNow: () => void;
}

const clock = (ts: number) =>
  new Date(ts).toLocaleTimeString('es-MX', { hour: '2-digit', minute: '2-digit', hour12: false });
const sameDay = (a: number, b: number) => new Date(a).toDateString() === new Date(b).toDateString();
const dayClock = (ts: number, now: number) => {
  if (sameDay(ts, now)) return clock(ts);
  const yesterday = new Date(now);
  yesterday.setDate(yesterday.getDate() - 1);
  const day = sameDay(ts, yesterday.getTime())
    ? 'ayer'
    : new Date(ts).toLocaleDateString('es-MX', { weekday: 'short', day: 'numeric' });
  return `${day}, ${clock(ts)}`;
};
const interval = (a: number, b: number, now: number) =>
  `${dayClock(a, now)} a ${sameDay(a, b) ? clock(b) : dayClock(b, now)}`;
const span = (ms: number) => {
  const m = Math.round(Math.abs(ms) / MIN);
  // Espacios duros para que la cifra no se separe de su unidad al partir el renglón
  if (m < 60) return `${m}\u00a0min`;
  return m % 60 ? `${Math.floor(m / 60)}\u00a0h ${m % 60}\u00a0min` : `${m / 60}\u00a0h`;
};

export function GlucoseChart(p: Props) {
  const { points, unit, low, high, from, to, now } = p;
  const [boxRef, W, scale] = useWidth<HTMLDivElement>(1088);
  const [hover, setHover] = useState<number | null>(null);
  const [sel, setSel] = useState<Selection>(null);
  const [byKeyboard, setByKeyboard] = useState(false);
  const drag = useRef<{ x: number; ts: number; moved: boolean } | null>(null);

  const small = W < 640;
  const H = small ? 270 : 340;
  const left = 10 + 32 * scale;
  const right = W - (small ? 14 : 18);
  const top = 34 * scale;
  const lane = p.treatments.length > 0 ? 46 : 8;
  const bottom = H - 24 * scale - lane;

  const visible = useMemo(
    () => points.filter((q) => q.timestamp >= from && q.timestamp <= to),
    [points, from, to]
  );
  const events = useMemo(
    () => p.treatments.filter((t) => t.timestamp >= from && t.timestamp <= to).sort((a, b) => a.timestamp - b.timestamp),
    [p.treatments, from, to]
  );
  const forecast = useMemo(
    () => (p.atNow && p.hours <= FORECAST_MAX_HOURS ? freshForecast(p.forecast, now) : []),
    [p.forecast, now, p.atNow, p.hours]
  );
  // Lo que se puede señalar: las lecturas y, tras la última, la línea punteada
  const pickable = useMemo(() => [...visible, ...forecast.filter((f) => f.line).slice(1)], [visible, forecast]);
  const viewTo = forecast.length > 1 ? Math.max(to, forecast[forecast.length - 1].timestamp) : to;

  const [yMin, yMax] = useMemo(() => {
    let lo = low - 16;
    let hi = high + 24;
    for (const q of visible) {
      lo = Math.min(lo, q.mgdl - 8);
      hi = Math.max(hi, q.mgdl + 12);
    }
    for (const { glucose } of events) {
      if (!glucose) continue;
      lo = Math.min(lo, glucose - 8);
      hi = Math.max(hi, glucose + 12);
    }
    for (const f of forecast) {
      lo = Math.min(lo, f.low - 4);
      hi = Math.max(hi, f.high + 4);
    }
    return [lo, hi];
  }, [visible, events, forecast, low, high]);

  // Encuadre que se está pintando: coincide con el pedido salvo durante la transición
  const { view, moving } = useViewTween([from, viewTo, yMin, yMax], points.length > 0);
  const [vFrom, vTo, vMin, vMax] = view;
  const inView = (ts: number) => ts >= vFrom && ts <= vTo;
  const x = (ts: number) => left + ((ts - vFrom) / (vTo - vFrom)) * (right - left);
  const y = (v: number) => top + (1 - (v - vMin) / (vMax - vMin)) * (bottom - top);

  const pointAt = (clientX: number, el: Element) => {
    const px = clientX - el.getBoundingClientRect().left;
    const ts = vFrom + ((px - left) / (right - left)) * (vTo - vFrom);
    return pickable[nearestIndex(pickable, ts)].timestamp;
  };
  const at = (ts: number) => points[nearestIndex(points, ts)];
  // Solo se miden lecturas: en lo punteado, un tramo acaba en la última
  const measured = (ts: number) => at(ts).timestamp;

  // ---- Ratón y dedo
  const onDown = (e: PointerEvent<HTMLDivElement>) => {
    setByKeyboard(false);
    if (!visible.length || e.button !== 0) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    drag.current = { x: e.clientX, ts: pointAt(e.clientX, e.currentTarget), moved: false };
  };
  const onPointerMove = (e: PointerEvent<HTMLDivElement>) => {
    if (!visible.length) return;
    const ts = pointAt(e.clientX, e.currentTarget);
    const d = drag.current;
    if (d && Math.abs(e.clientX - d.x) > 6) d.moved = true;
    const measuring = sel?.kind === 'range' && sel.open;
    if (e.pointerType === 'mouse') {
      setByKeyboard(false);
      setHover(ts);
      if (d?.moved) setSel({ kind: 'range', a: measured(d.ts), b: measured(ts), open: true });
      else if (measuring && !d) setSel({ ...sel, b: measured(ts) });
    } else if (d?.moved) {
      setSel(measuring ? { ...sel, b: measured(ts) } : { kind: 'point', ts });
    }
  };
  const onUp = (e: PointerEvent<HTMLDivElement>) => {
    const d = drag.current;
    drag.current = null;
    if (!d || !visible.length) return;
    const measuring = sel?.kind === 'range' && sel.open;
    if (e.pointerType === 'mouse') {
      if (measuring) setSel({ ...sel, open: false });
      else if (!d.moved) setSel(sel && sel.kind !== 'point' ? null : { kind: 'point', ts: d.ts });
    } else if (!d.moved) {
      setSel(measuring ? { ...sel, b: measured(d.ts) } : { kind: 'point', ts: d.ts });
    }
  };

  // ---- Teclado
  const onKey = (e: KeyboardEvent<HTMLDivElement>) => {
    if (!visible.length) return;
    const measuring = sel?.kind === 'range' && sel.open;
    const current = measuring ? sel.b : sel?.kind === 'point' ? sel.ts : visible[visible.length - 1].timestamp;
    const list = measuring ? visible : pickable;
    const go = (ts: number) => setSel(measuring ? { ...sel, b: ts } : { kind: 'point', ts });
    const step = (dir: number) => {
      const i = nearestIndex(list, current);
      const j = nearestIndex(list, current + dir * ((to - from) / (e.shiftKey ? 12 : 72)));
      go(list[Math.min(list.length - 1, Math.max(0, j === i ? i + dir : j))].timestamp);
    };
    if (e.key === 'ArrowLeft' || e.key === 'ArrowDown') step(-1);
    else if (e.key === 'ArrowRight' || e.key === 'ArrowUp') step(1);
    else if (e.key === 'Home') go(list[0].timestamp);
    else if (e.key === 'End') go(list[list.length - 1].timestamp);
    else if (e.key === 'Enter' || e.key === ' ') {
      setSel(measuring ? { ...sel, open: false } : { kind: 'range', a: measured(current), b: measured(current), open: true });
    } else if (e.key === 'Escape') setSel(null);
    else return;
    setByKeyboard(true);
    e.preventDefault();
  };

  // ---- Lo que está señalado
  const cursorTs = sel?.kind === 'range' && sel.open ? sel.b : (hover ?? (sel?.kind === 'point' ? sel.ts : null));
  const cursor =
    cursorTs !== null && visible.length && cursorTs >= from && cursorTs <= viewTo ? pickable[nearestIndex(pickable, cursorTs)] : null;
  const guess = cursor && 'line' in cursor ? cursor : null;
  const event = sel?.kind === 'event' ? p.treatments.find((t) => t.id === sel.id) : undefined;
  const effect = useMemo(
    () => (event && !event.glucose ? describeEffect(event, points, p.treatments, now) : null),
    [event, points, p.treatments, now]
  );
  const range = sel?.kind === 'range' ? [Math.min(sel.a, sel.b), Math.max(sel.a, sel.b)] : null;
  const shade = range ?? (event && !event.glucose ? [event.timestamp, event.timestamp + EFFECT_MS] : null);
  const clampX = (ts: number) => Math.min(right, Math.max(left, x(ts)));

  const last = points[points.length - 1];
  const fmt = (v: number) => formatGlucose(v, unit);
  // La línea puede acabar antes que su margen
  const end = forecast.filter((f) => f.line).pop();
  const ahead = end && end !== forecast[0] ? `${fmt(end.mgdl)} ${unit} en ${span(end.timestamp - forecast[0].timestamp)}` : null;
  const clear = () => setSel(null);

  let readout: ReactNode;
  if (range) {
    const [a, b] = [at(range[0]), at(range[1])];
    const s = computeStats(
      points.filter((q) => q.timestamp >= range[0] && q.timestamp <= range[1]),
      low,
      high
    );
    readout =
      a === b ? (
        <Readout
          lead={fmt(a.mgdl)}
          title={`Midiendo desde las ${clock(a.timestamp)}`}
          detail="Muévete por la curva hasta donde quieras medir."
          onClear={clear}
        />
      ) : (
        <Readout
          lead={`${fmt(a.mgdl)} → ${fmt(b.mgdl)}`}
          title={`${formatDelta(b.mgdl - a.mgdl, unit)} en ${span(b.timestamp - a.timestamp)}`}
          detail={`${interval(a.timestamp, b.timestamp, now)}. Promedio ${fmt(s.averageMgdl)}, mínima ${fmt(s.minMgdl)}, máxima ${fmt(s.maxMgdl)}, ${Math.round(s.inRangePct)} % en rango.`}
          onClear={clear}
        />
      );
  } else if (event?.glucose) {
    const sensor = points.length ? at(event.timestamp) : null;
    const close = sensor && Math.abs(sensor.timestamp - event.timestamp) <= 10 * MIN ? sensor : null;
    readout = (
      <Readout
        lead={fmt(event.glucose)}
        title={`${event.eventType}, ${dayClock(event.timestamp, now)}`}
        detail={[
          close
            ? `El sensor marcaba ${fmt(close.mgdl)} en ese momento${Math.round(close.mgdl - event.glucose) ? ` (${formatDelta(close.mgdl - event.glucose, unit)})` : ''}.`
            : 'No hay lectura del sensor cerca de esa hora para comparar.',
          event.notes,
        ]
          .filter(Boolean)
          .join(' ')}
        onClear={clear}
      />
    );
  } else if (event) {
    const what = eventAmount(event, unit);
    readout = (
      <Readout
        lead={effect ? `${fmt(effect.before.mgdl)} → ${fmt(effect.extreme.mgdl)}` : undefined}
        title={`${event.eventType}${what ? ` (${what})` : ''}, ${dayClock(event.timestamp, now)}`}
        detail={
          effect
            ? [
                event.notes && `${event.notes.replace(/[.\s]+$/, '')}.`,
                `${effect.isPeak ? 'Máximo' : 'Mínimo'}${effect.ongoing ? ' hasta ahora' : ''}: ${span(effect.extreme.timestamp - event.timestamp)} después (${formatDelta(effect.extreme.mgdl - effect.before.mgdl, unit)}).`,
                effect.after2h && `A las 2\u00a0h, ${fmt(effect.after2h.mgdl)}.`,
                effect.overlaps &&
                  `En ese tiempo también hubo: ${effect.overlaps.eventType.toLowerCase()}, ${clock(effect.overlaps.timestamp)}.`,
              ]
                .filter(Boolean)
                .join(' ')
            : [event.notes && `${event.notes.replace(/[.\s]+$/, '')}.`, 'Todavía no hay lecturas suficientes para ver qué pasó después.'].filter(Boolean).join(' ')
        }
        onClear={clear}
      />
    );
  } else if (guess) {
    readout = (
      <Readout
        lead={`≈ ${fmt(guess.mgdl)}`}
        title={`Predicción, en ${span(guess.timestamp - forecast[0].timestamp)}`}
        detail={`Dos de cada tres veces queda entre ${fmt(guess.low)} y ${fmt(guess.high)}.`}
        onClear={sel ? clear : undefined}
      />
    );
  } else if (cursor) {
    readout = (
      <Readout
        lead={fmt(cursor.mgdl)}
        title={`${getZoneLabel(getGlucoseZone(cursor.mgdl, low, high))}, ${dayClock(cursor.timestamp, now)}`}
        detail={
          last && last !== cursor
            ? `Hace ${span(now - cursor.timestamp)}. ${
                Math.round(last.mgdl - cursor.mgdl) === 0
                  ? 'Igual que ahora'
                  : `${formatDelta(last.mgdl - cursor.mgdl, unit)} desde entonces`
              }.`
            : 'Es la lectura más reciente.'
        }
        onClear={sel ? clear : undefined}
        action={
          sel ? { label: 'Medir desde aquí', run: () => setSel({ kind: 'range', a: cursor.timestamp, b: cursor.timestamp, open: true }) } : undefined
        }
      />
    );
  } else if (visible.length === 0) {
    readout = (
      <p className="text-[0.9375rem] sm:self-center" style={{ color: 'var(--hero-soft)' }}>
        No hay lecturas en este periodo.
      </p>
    );
  } else {
    readout = null;
  }

  const text = useLinger(
    readout ? { key: sel?.kind === 'event' ? sel.id : range ? 'range' : cursor ? 'point' : 'empty', node: readout } : null
  );
  const pointer = useLinger(cursor);
  const marker = pointer.shown;
  const markerAhead = marker !== null && 'line' in marker;

  // Eventos muy juntos comparten botón; cada toque pasa al siguiente
  const groups: { left: number; items: TreatmentEvent[] }[] = [];
  for (const t of moving ? p.treatments.filter((e) => inView(e.timestamp)).reverse() : events) {
    const g = groups[groups.length - 1];
    if (g && x(t.timestamp) - g.left < 46) g.items.push(t);
    else groups.push({ left: x(t.timestamp), items: [t] });
  }
  const pick = (items: TreatmentEvent[]) => {
    const i = items.findIndex((t) => sel?.kind === 'event' && t.id === sel.id);
    setSel(i === items.length - 1 ? null : { kind: 'event', id: items[i + 1].id });
  };

  const labelW = (markerAhead ? 144 : 122) * scale;
  const glide = byKeyboard || moving ? undefined : 'glide';
  // La entrada escalonada es solo de la primera carga
  const first = useRef(true);
  const loaded = points.length > 0;
  useLayoutEffect(() => {
    if (!loaded) return;
    const id = window.setTimeout(() => (first.current = false), 1200);
    return () => window.clearTimeout(id);
  }, [loaded]);
  const title = p.atNow
    ? p.hours === 168
      ? 'Últimos 7 días'
      : `Últimas ${p.hours} horas`
    : interval(from, to, now);

  return (
    <section aria-label="Gráfica de glucosa" className="pt-7 sm:pt-10">
      <div className="no-print flex flex-wrap items-center justify-between gap-3">
        <Periods hours={p.hours} onHours={p.onHours} layoutKey={`${W}/${scale}`} />
        <div className="flex w-full items-center justify-between gap-1 sm:w-auto">
          <NavButton label="Ver antes" disabled={!points.length || points[0].timestamp >= from} onClick={() => p.onMove(-1)}>
            <ChevronLeft aria-hidden="true" className="h-6 w-6" />
          </NavButton>
          <span key={title.replace(/\d+:\d+/g, '')} className="swap min-w-0 text-center text-[0.9375rem] font-semibold">{title}</span>
          <NavButton label="Ver después" disabled={p.atNow} onClick={() => p.onMove(1)}>
            <ChevronRight aria-hidden="true" className="h-6 w-6" />
          </NavButton>
          {!p.atNow && (
            <button type="button" onClick={p.onNow} className="min-h-11 rounded-full bg-(--hero-tint) px-4 text-[0.9375rem] font-semibold">
              Ahora
            </button>
          )}
        </div>
      </div>

      <div className={`no-print mt-4 flex items-start sm:min-h-[4.5rem] ${text.shown ? 'min-h-[4.5rem]' : ''}`}>
        {text.shown && (
          <div key={text.shown.key} className="reveal flex w-full self-stretch" data-open={text.open} inert={!text.open}>
            {text.shown.node}
          </div>
        )}
      </div>

      <div ref={boxRef} className="relative select-none" style={{ height: H }}>
        <svg width={W} height={H} className="block overflow-visible" role="img" aria-label={
          visible.length
            ? `${title}: mínima ${fmt(Math.min(...visible.map((q) => q.mgdl)))}, máxima ${fmt(Math.max(...visible.map((q) => q.mgdl)))}, última ${fmt(visible[visible.length - 1].mgdl)} ${unit}${ahead ? `. Predicción: cerca de ${ahead}` : ''}`
            : `${title}: sin lecturas`
        }>
          <Plot
            key={points.length ? 'data' : 'empty'}
            {...{ points, forecast, unit, low, high, W, scale, left, right, top, bottom, small }}
            from={vFrom}
            to={vTo}
            yMin={vMin}
            yMax={vMax}
            axisY={H - 6}
          />
          {shade && shade[1] > vFrom && shade[0] < vTo && (
            <rect
              key={event?.id ?? 'range'}
              className={event ? 'wipe' : undefined}
              x={clampX(shade[0])}
              y={top}
              width={Math.max(1, clampX(shade[1]) - clampX(shade[0]))}
              height={bottom - top}
              fill="var(--hero-ink)"
              fillOpacity={0.14}
            />
          )}
          {effect && [effect.before, effect.extreme].map((q, i) => (
            inView(q.timestamp) && <Dot key={`${event?.id}${i}`} cx={x(q.timestamp)} cy={y(q.mgdl)} r={8} delay={i * 80 + 60} />
          ))}
          {/* Medición capilar: un rombo en su valor, para compararla con la curva */}
          {events.map(
            (t) =>
              t.glucose &&
              inView(t.timestamp) && (
                <rect
                  key={t.id}
                  x={-7}
                  y={-7}
                  width={14}
                  height={14}
                  rx={2.5}
                  transform={`translate(${x(t.timestamp)} ${y(t.glucose)}) rotate(45)`}
                  fill={t.id === event?.id ? 'var(--hero-ink)' : 'var(--hero)'}
                  stroke="var(--hero-ink)"
                  strokeWidth={3}
                />
              )
          )}
          {range && range.map((ts, i) => inView(ts) && <Dot key={i} cx={x(ts)} cy={y(at(ts).mgdl)} r={8} />)}
          {last && inView(last.timestamp) && (
            <g transform={`translate(${x(last.timestamp)} ${y(last.mgdl)})`}>
              {/* Una onda por lectura nueva: dice que sigue llegando sin moverse todo el tiempo */}
              <circle
                key={last.timestamp}
                className="reading-ping"
                style={delay(first.current ? 800 : 0)}
                cx={0}
                cy={0}
                r={small ? 9 : 12}
                fill="var(--hero-dot)"
              />
              <circle
                className="pop"
                style={delay(first.current ? 760 : 0)}
                cx={0}
                cy={0}
                r={small ? 9 : 12}
                fill="var(--hero-dot)"
              />
            </g>
          )}
          {marker && (
            <g className="reveal-fade" data-open={pointer.open}>
              <g className={glide} style={shift(x(marker.timestamp), 0)}>
                <line y1={top} y2={bottom} stroke="var(--hero-ink)" strokeWidth={markerAhead ? 2 : 1.5} strokeDasharray={markerAhead ? '1 6' : undefined} strokeLinecap="round" />
              </g>
              <g className={glide} style={shift(x(marker.timestamp), y(marker.mgdl))}>
                {markerAhead ? <circle r={7} fill="var(--hero)" stroke="var(--hero-ink)" strokeWidth={3} /> : <Dot cx={0} cy={0} r={9} />}
              </g>
              <g className={glide} style={shift(Math.min(right - labelW, Math.max(left, x(marker.timestamp) - labelW / 2)), 0)}>
                <g className="reveal" data-open={pointer.open}>
                <rect width={labelW} height={29 * scale} rx={14.5 * scale} fill="var(--hero-ink)" />
                <text x={labelW / 2} y={20 * scale} textAnchor="middle" fontSize={15 * scale} fontWeight={700} fill="var(--hero)" className="tnum">
                  {markerAhead && '≈ '}
                  {fmt(marker.mgdl)}
                  <tspan fontWeight={500}>{`  a las ${clock(marker.timestamp)}`}</tspan>
                </text>
                </g>
              </g>
            </g>
          )}
        </svg>

        <div
          role="slider"
          tabIndex={visible.length ? 0 : -1}
          aria-label="Recorrer la curva"
          aria-disabled={!visible.length}
          aria-valuemin={0}
          aria-valuemax={Math.max(0, pickable.length - 1)}
          aria-valuenow={visible.length ? nearestIndex(pickable, cursor?.timestamp ?? visible[visible.length - 1].timestamp) : 0}
          aria-valuetext={
            guess
              ? `Predicción: cerca de ${fmt(guess.mgdl)} ${unit} en ${span(guess.timestamp - forecast[0].timestamp)}, entre ${fmt(guess.low)} y ${fmt(guess.high)}`
              : cursor
              ? `${fmt(cursor.mgdl)} ${unit}, ${getZoneLabel(getGlucoseZone(cursor.mgdl, low, high)).toLowerCase()}, ${dayClock(cursor.timestamp, now)}`
              : 'Usa las flechas para recorrer las lecturas y Enter para medir un tramo'
          }
          className="absolute inset-x-0 top-0 cursor-crosshair touch-pan-y rounded-2xl"
          style={{ height: bottom }}
          onPointerDown={onDown}
          onPointerMove={onPointerMove}
          onPointerUp={onUp}
          onPointerCancel={() => (drag.current = null)}
          onPointerLeave={() => setHover(null)}
          onKeyDown={onKey}
        />

        {groups.map((g, i) => {
          const active = g.items.find((t) => t.id === event?.id);
          const t = active ?? g.items[0];
          const Icon = t.carbs ? Utensils : t.insulin ? Syringe : t.glucose ? Droplet : /ejerc|exerc/i.test(t.eventType) ? Footprints : StickyNote;
          return (
            <button
              key={g.items[0].id}
              type="button"
              aria-pressed={Boolean(active)}
              aria-label={`${g.items.map((i) => `${i.eventType} ${clock(i.timestamp)}`).join(', ')}. ${t.glucose ? 'Comparar con el sensor' : 'Ver qué pasó después'}`}
              onClick={() => pick(g.items)}
              className="pop absolute left-0 flex h-[44px] w-[44px] items-center justify-center"
              style={{ ...delay(first.current ? 500 + i * 50 : 0), translate: `${Math.round(Math.min(W - 44, Math.max(0, g.left - 22)))}px`, top: bottom + 2 }}
            >
              <span
                className="event-dot relative flex h-8 w-8 max-w-full items-center justify-center rounded-full"
                style={active ? { backgroundColor: 'var(--hero-ink)', color: 'var(--hero)' } : { backgroundColor: 'color-mix(in srgb, var(--hero-ink) 20%, transparent)' }}
              >
                <Icon aria-hidden="true" className="h-4 w-4" />
                {g.items.length > 1 && (
                  <span
                    data-badge="" className="tnum absolute -right-1.5 -top-1.5 flex h-[18px] min-w-[18px] items-center justify-center rounded-full px-1 text-[13px] font-bold leading-none"
                    style={{ backgroundColor: 'var(--hero-dot)', color: 'var(--hero-on-dot)' }}
                  >
                    {g.items.length}
                  </span>
                )}
              </span>
            </button>
          );
        })}
      </div>
      {ahead && (
        <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--hero-soft)' }} aria-hidden="true">
          Punteado: cerca de {ahead}, estimado
        </p>
      )}
    </section>
  );
}

const delay = (ms: number) => ({ '--delay': `${ms}ms` }) as CSSProperties;
const shift = (dx: number, dy: number): CSSProperties => ({ transform: `translate(${dx}px, ${dy}px)` });

function Dot({ delay: ms = 0, ...p }: { cx: number; cy: number; r: number; delay?: number }) {
  return <circle {...p} className="pop" style={delay(ms)} fill="var(--hero-ink)" stroke="var(--hero)" strokeWidth={3} />;
}

const PERIOD_ROW = 'flex w-full flex-wrap p-1';
const PERIOD_ITEM =
  'flex min-h-11 flex-auto items-center justify-center rounded-full px-1.5 text-[0.9375rem] font-semibold whitespace-nowrap sm:flex-none sm:px-5';
const periodName = (h: number) => (h === 168 ? '7 d' : `${h} h`);

/** La marca se desliza: una copia ya activa de la fila se recorta sobre el periodo elegido. */
function Periods(p: { hours: number; onHours: (h: number) => void; layoutKey: string }) {
  const row = useRef<HTMLDivElement | null>(null);
  const [clip, setClip] = useState('inset(0 100% 0 0)');
  const [ready, setReady] = useState(false);
  useLayoutEffect(() => {
    const el = row.current?.querySelector<HTMLElement>('[aria-pressed="true"]');
    const box = row.current;
    if (!el || !box) return;
    const r = box.offsetWidth - el.offsetLeft - el.offsetWidth;
    const b = box.offsetHeight - el.offsetTop - el.offsetHeight;
    setClip(`inset(${el.offsetTop}px ${r}px ${b}px ${el.offsetLeft}px round 999px)`);
    const id = requestAnimationFrame(() => setReady(true));
    return () => cancelAnimationFrame(id);
  }, [p.hours, p.layoutKey]);
  return (
    <div className="relative w-full rounded-[1.625rem] bg-(--hero-tint) sm:w-auto">
      <div ref={row} role="group" aria-label="Periodo" className={PERIOD_ROW}>
        {PERIODS.map((h) => (
          <button key={h} type="button" aria-pressed={p.hours === h} onClick={() => p.onHours(h)} className={PERIOD_ITEM}>
            {periodName(h)}
          </button>
        ))}
      </div>
      <div
        aria-hidden="true"
        className={`pointer-events-none absolute inset-0 ${PERIOD_ROW} ${ready ? 'slide-clip' : ''}`}
        style={{ clipPath: clip, backgroundColor: 'var(--hero-ink)', color: 'var(--hero)' }}
      >
        {PERIODS.map((h) => (
          <span key={h} className={PERIOD_ITEM}>
            {periodName(h)}
          </span>
        ))}
      </div>
    </div>
  );
}

function NavButton(p: { label: string; disabled: boolean; onClick: () => void; children: ReactNode }) {
  return (
    <button
      type="button"
      aria-label={p.label}
      title={p.label}
      disabled={p.disabled}
      onClick={p.onClick}
      className="flex h-[44px] w-[44px] shrink-0 items-center justify-center rounded-full enabled:hover:bg-(--hero-tint) disabled:opacity-35"
    >
      {p.children}
    </button>
  );
}

function Readout(p: {
  lead?: string;
  title: string;
  detail: string;
  onClear?: () => void;
  action?: { label: string; run: () => void };
}) {
  return (
    <div className="flex w-full flex-wrap content-start items-center gap-x-5 gap-y-1 sm:flex-nowrap sm:content-center">
      <span className="font-display tnum mr-auto text-3xl font-bold whitespace-nowrap sm:mr-0 sm:text-4xl">{p.lead}</span>
      <div className="order-last w-full min-w-0 sm:order-none sm:w-auto sm:flex-1">
        <p className="text-[1.0625rem] font-semibold">{p.title}</p>
        <p className="text-[0.9375rem]" style={{ color: 'var(--hero-soft)' }}>
          {p.detail}
        </p>
      </div>
      {p.action && (
        <button type="button" onClick={p.action.run} className="min-h-11 rounded-full bg-(--hero-tint) px-4 text-[0.9375rem] font-semibold whitespace-nowrap">
          {p.action.label}
        </button>
      )}
      {p.onClear && (
        <button type="button" onClick={p.onClear} aria-label="Quitar selección" className="flex h-[44px] w-[44px] items-center justify-center rounded-full hover:bg-(--hero-tint)">
          <X aria-hidden="true" className="h-5 w-5" />
        </button>
      )}
    </div>
  );
}

interface PlotProps {
  points: GlucosePoint[];
  forecast: ForecastPoint[];
  unit: GlucoseUnit;
  low: number;
  high: number;
  from: number;
  to: number;
  W: number;
  scale: number;
  left: number;
  right: number;
  top: number;
  bottom: number;
  yMin: number;
  yMax: number;
  axisY: number;
  small: boolean;
}

/** Ejes y curva. Va aparte y memorizado para que mover el cursor no redibuje miles de puntos. */
const Plot = memo(function Plot(p: PlotProps) {
  const { left, right, top, bottom, low, high, from, to, scale } = p;
  const x = (ts: number) => left + ((ts - from) / (to - from)) * (right - left);
  const y = (v: number) => top + (1 - (v - p.yMin) / (p.yMax - p.yMin)) * (bottom - top);

  const yTicks = [low, high];
  const minGap = (20 * scale * (p.yMax - p.yMin)) / (bottom - top);
  for (const v of p.unit === 'mmol/L' ? [54, 126, 216, 252, 288, 324, 360] : [50, 125, 220, 260, 300, 350]) {
    if (v > p.yMin && v < p.yMax && yTicks.every((t) => Math.abs(t - v) >= minGap)) yTicks.push(v);
  }

  // Marcas en horas redondas del reloj local
  const hours = (to - from) / HOUR;
  const fits = (right - left) / (62 * scale);
  const step = (hours > 48 ? [24, 48, 72] : [0.5, 1, 2, 3, 6, 12]).find((s) => hours / s <= fits) ?? (hours > 48 ? 72 : 12);
  const xTicks: { ts: number; label: string }[] = [];
  const d = new Date(from);
  d.setHours(0, 0, 0, 0);
  while (d.getTime() <= to) {
    if (d.getTime() >= from) {
      const midnight = d.getHours() === 0 && d.getMinutes() === 0;
      xTicks.push({
        ts: d.getTime(),
        label: midnight ? d.toLocaleDateString('es-MX', { weekday: 'short', day: 'numeric' }) : clock(d.getTime()),
      });
    }
    if (step >= 24) d.setDate(d.getDate() + step / 24);
    else d.setMinutes(d.getMinutes() + step * 60);
  }
  const half = 24 * scale;

  const runs = useMemo(() => {
    // Tramos fijos en el reloj, para que la curva no tiemble al deslizarse. Los de 5 min se
    // promedian; en los más largos se guarda mínimo y máximo para no perder picos
    const wanted = ((to - from) / (right - left)) * 3;
    const size = ([5, 10, 20, 40].find((m) => m * MIN >= wanted) ?? 80) * MIN;
    const lead = Math.max(0, nearestIndex(p.points, from) - 6);
    const seen = p.points.slice(lead, p.points.length ? nearestIndex(p.points, to) + 7 : 0);
    const out: GlucosePoint[][] = [];
    let bucket: GlucosePoint[] = [];
    const flush = () => {
      if (!bucket.length) return;
      const run = out[out.length - 1];
      if (size > 6 * MIN) {
        const lo = bucket.reduce((a, q) => (q.mgdl < a.mgdl ? q : a));
        const hi = bucket.reduce((a, q) => (q.mgdl > a.mgdl ? q : a));
        run.push(...(lo === hi ? [lo] : lo.timestamp < hi.timestamp ? [lo, hi] : [hi, lo]));
      } else {
        const mean = (f: (q: GlucosePoint) => number) => bucket.reduce((s, q) => s + f(q), 0) / bucket.length;
        run.push({ ...bucket[0], timestamp: mean((q) => q.timestamp), mgdl: mean((q) => q.mgdl) });
      }
      bucket = [];
    };
    seen.forEach((q, i) => {
      const prev = seen[i - 1];
      if (!prev || q.timestamp - prev.timestamp > GAP_MS) {
        flush();
        out.push([]);
      } else if (bucket.length && Math.floor(q.timestamp / size) !== Math.floor(bucket[0].timestamp / size)) flush();
      bucket.push(q);
    });
    flush();
    const end = seen[seen.length - 1];
    if (end) out[out.length - 1].push(end);
    return out;
  }, [p.points, from, to, left, right]);

  const lines = runs.map((r) => smooth(r.map((q) => ({ x: x(q.timestamp), y: y(q.mgdl) }))));
  const area = runs
    .map((r, i) => `${lines[i]}L${x(r[r.length - 1].timestamp).toFixed(1)} EDGE L${x(r[0].timestamp).toFixed(1)} EDGE Z`)
    .join('');

  const forecastLine =
    p.forecast.length > 1
      ? smooth(p.forecast.filter((f) => f.line).map((f) => ({ x: x(f.timestamp), y: y(f.mgdl) })))
      : '';
  const forecastBand =
    p.forecast.length > 1
      ? smoothBand(
          p.forecast.map((f) => ({ x: x(f.timestamp), y: y(f.high) })),
          p.forecast.map((f) => ({ x: x(f.timestamp), y: y(f.low) }))
        )
      : '';

  // La curva toma el color de la zona por la que pasa: calienta de amarillo a rojo al subir de
  // rango y se vuelve azul por debajo. Un solo degradado vertical fijado a la escala.
  const plotH = bottom + 8;
  const stop = (v: number) => Math.min(1, Math.max(0, y(v) / plotH));
  const zones = [
    { at: stop(STANDARD.veryHigh), color: 'var(--hero-very-high)' },
    { at: stop(high), color: 'var(--hero-high)' },
    { at: stop(high), color: 'var(--hero-line)' },
    { at: stop(low), color: 'var(--hero-line)' },
    { at: stop(low), color: 'var(--hero-low)' },
  ];

  return (
    <g>
      <linearGradient id="zone-line" gradientUnits="userSpaceOnUse" x1={0} x2={0} y1={0} y2={plotH}>
        {zones.map((z, i) => (
          <stop key={i} offset={z.at} style={{ stopColor: z.color }} />
        ))}
      </linearGradient>
      <clipPath id="above-range">
        <rect x={left} y={0} width={right - left} height={Math.max(0, y(high))} />
      </clipPath>
      <clipPath id="plot-area">
        <rect x={left - 4} y={0} width={right - left + 8} height={bottom + 8} />
      </clipPath>
      <clipPath id="below-range">
        <rect x={left} y={y(low)} width={right - left} height={Math.max(0, bottom - y(low))} />
      </clipPath>
      <rect x={left} y={y(high)} width={right - left} height={y(low) - y(high)} fill="var(--hero-ink)" fillOpacity={0.07} />
      {yTicks.map((v) => {
        const limit = v === low || v === high;
        return (
          <g key={v}>
            <line
              x1={left}
              x2={right}
              y1={y(v)}
              y2={y(v)}
              stroke="var(--hero-ink)"
              strokeOpacity={limit ? 0.55 : 0.16}
              strokeDasharray={limit ? '2 6' : undefined}
              strokeLinecap="round"
              strokeWidth={limit ? 1.5 : 1}
            />
            <text
              x={left - 9}
              y={y(v) + 4.5 * scale}
              textAnchor="end"
              fontSize={13 * scale}
              fontWeight={limit ? 700 : 400}
              fill={limit ? 'var(--hero-ink)' : 'var(--hero-soft)'}
              className="tnum"
            >
              {formatGlucose(v, p.unit)}
            </text>
          </g>
        );
      })}
      {xTicks
        .filter((t) => x(t.ts) >= left + half * 0.4 && x(t.ts) <= p.W - half)
        .map((t) => (
          <text key={t.ts} x={x(t.ts)} y={p.axisY} textAnchor="middle" fontSize={13 * scale} fill="var(--hero-soft)" className="tnum">
            {t.label}
          </text>
        ))}
      <g className={runs.length ? 'draw' : undefined}>
      <g clipPath="url(#plot-area)">
      {/* Relleno solo donde la curva sale del rango: se ve cuánto y por cuánto tiempo */}
      <path d={area.replaceAll('EDGE', y(high).toFixed(1))} clipPath="url(#above-range)" fill="url(#zone-line)" fillOpacity={0.2} />
      <path d={area.replaceAll('EDGE', y(low).toFixed(1))} clipPath="url(#below-range)" fill="url(#zone-line)" fillOpacity={0.2} />
      {forecastBand && <path d={forecastBand} fill="var(--hero-ink)" fillOpacity={0.14} />}
      {forecastLine && (
        <path
          d={forecastLine}
          fill="none"
          stroke="url(#zone-line)"
          strokeWidth={p.small ? 3.5 : 4.5}
          strokeLinecap="round"
          strokeDasharray="0.5 8"
          strokeDashoffset={8}
        />
      )}
      {lines.map((l, i) => (
        <path
          key={i}
          d={l}
          fill="none"
          stroke="url(#zone-line)"
          strokeWidth={hours > 24 ? 2.5 : p.small ? 5 : 7}
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      ))}
      </g>
      </g>
    </g>
  );
});

/** Pendientes de una cúbica monótona: suaviza sin inventar picos ni valles que no están en los datos. */
function monotoneSlopes(pts: { x: number; y: number }[]): number[] {
  const n = pts.length;
  if (n < 2) return pts.map(() => 0);
  const d = pts.slice(1).map((q, i) => (q.y - pts[i].y) / Math.max(0.001, q.x - pts[i].x));
  return pts.map((_, i) => {
    if (i === 0) return d[0];
    if (i === n - 1) return d[n - 2];
    return d[i - 1] * d[i] <= 0 ? 0 : (2 * d[i - 1] * d[i]) / (d[i - 1] + d[i]);
  });
}

/** Curva cúbica monótona: suaviza sin inventar picos ni valles que no están en los datos. */
function smooth(pts: { x: number; y: number }[]): string {
  if (pts.length === 0) return '';
  if (pts.length === 1) return `M${pts[0].x} ${pts[0].y}h0.01`;
  const m = monotoneSlopes(pts);
  let out = `M${pts[0].x.toFixed(1)} ${pts[0].y.toFixed(1)}`;
  for (let i = 1; i < pts.length; i++) {
    const a = pts[i - 1];
    const b = pts[i];
    const h = (b.x - a.x) / 3;
    out += `C${(a.x + h).toFixed(1)} ${(a.y + m[i - 1] * h).toFixed(1)} ${(b.x - h).toFixed(1)} ${(b.y - m[i] * h).toFixed(1)} ${b.x.toFixed(1)} ${b.y.toFixed(1)}`;
  }
  return out;
}

/** Área entre dos curvas suaves: va por la de arriba y vuelve por la de abajo. */
function smoothBand(upper: { x: number; y: number }[], lower: { x: number; y: number }[]): string {
  if (upper.length < 2 || upper.length !== lower.length) return '';
  const m = monotoneSlopes(lower);
  const last = lower[lower.length - 1];
  let out = `${smooth(upper)}L${last.x.toFixed(1)} ${last.y.toFixed(1)}`;
  for (let i = lower.length - 1; i >= 1; i--) {
    const a = lower[i - 1];
    const b = lower[i];
    const h = (b.x - a.x) / 3;
    out += `C${(b.x - h).toFixed(1)} ${(b.y - m[i] * h).toFixed(1)} ${(a.x + h).toFixed(1)} ${(a.y + m[i - 1] * h).toFixed(1)} ${a.x.toFixed(1)} ${a.y.toFixed(1)}`;
  }
  return `${out}Z`;
}
