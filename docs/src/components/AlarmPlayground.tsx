import { useEffect, useMemo, useRef, useState, type CSSProperties, type KeyboardEvent, type PointerEvent, type ReactNode } from 'react';
import data from '../data/alarms.json';
import { DEFAULTS, limitRange, simulate, type Kind, type LimitKind, type Row, type Settings } from '../lib/alarms';
import { clamp, number, path, useWidth } from './ModelCharts';

const scenes = data as unknown as Record<string, Row[]>;

const REAL: [string, string, string][] = [
  ['real-deep', 'Baja hasta 28', 'Baja poco a poco durante casi dos horas. Así sonaría si nadie atiende la alarma.'],
  ['real-fast', 'Bajada rápida', 'Pierde unos 2 mg/dL por minuto. Mira cómo los avisos se juntan conforme se acerca.'],
  ['real-bounce', 'Baja, se frena y vuelve a bajar', 'Se queda un rato entre 85 y 75 antes de bajar del todo.'],
];
const MADE: [string, string, string][] = [
  ['fast', 'Rápida y se recupera', 'En cuanto empieza a subir, deja de repetirse.'],
  ['slow', 'Bajada lenta', 'Baja menos de 1 mg/dL por minuto: «Baja en camino» avisa tarde o no avisa, pero «Baja» se repite mientras siga.'],
  ['false', 'Falsa alarma', 'Iba directo a una baja y se frenó sola en 78. Es el precio de avisar con tiempo.'],
  ['low', 'Estable en 65', 'Suena mientras baja. Cuando se queda quieta, no insiste.'],
  ['urgent', 'Estable en 49', 'Tampoco cambia, pero por debajo de «Muy baja» se recuerda cada 30 minutos.'],
  ['meal', 'Subida al comer', 'Pasa de 250 y baja sola. Enciende «Alta» para ver la diferencia.'],
  ['high', 'Alta durante horas', 'Se queda en 285. Se recuerda cada 2 horas, o cada hora si sigue subiendo.'],
  ['gap', 'El sensor calla', 'Pasa casi una hora sin lecturas.'],
];
const SCENES = [...REAL, ...MADE];

const NAMES: Record<Kind, string> = {
  Urgent: 'Muy baja', Low: 'Baja', Forecast: 'Baja en camino', Elevated: 'Alta', High: 'Muy alta', Falling: 'Bajando rápido', Rising: 'Subiendo rápido', Lost: 'Sensor sin señal',
};
const BELL = 'M12 3a6 6 0 0 0-6 6v4l-2 3v1h16v-1l-2-3V9a6 6 0 0 0-6-6Zm-2.5 15.5a2.5 2.5 0 0 0 5 0Z';
const WARNING = 'M10.2 3h3.6l-.6 11h-2.4zM12 16.5a2.2 2.2 0 1 1 0 4.4 2.2 2.2 0 0 1 0-4.4Z';
const DOWN = 'M4.4 5 3 6.4l6 6 3.5-3.5 5 5H14V16h7V9h-2v3.5L12.5 6 9 9.5z';
const UP = 'M4.4 19 3 17.6l6-6 3.5 3.5 5-5H14V8h7v7h-2v-3.5L12.5 18 9 14.5z';
/** El dibujo de cada alarma, en un cuadro de 24. */
const GLYPHS: Record<Kind, string> = {
  Urgent: WARNING, High: WARNING, Low: BELL, Elevated: BELL, Forecast: DOWN, Falling: DOWN, Rising: UP,
  Lost: 'm6.4 5 5.6 5.6 5.6-5.6L19 6.4 13.4 12l5.6 5.6-1.4 1.4-5.6-5.6L6.4 19 5 17.6 10.6 12 5 6.4z',
};
const STILL = { pause: 'M7 5h4v14H7zM13 5h4v14h-4z', back: 'm12 4 7 8h-4v8H9v-8H5z', calm: 'M6 12a6 6 0 1 0 12 0a6 6 0 1 0-12 0Z' };

function Mark({ kind, x = 0, y = 0 }: { kind: Kind; x?: number; y?: number }) {
  return (
    <g transform={`translate(${x.toFixed(1)} ${y.toFixed(1)})`} className={`alarm-mark alarm-${kind}`}>
      <circle r="12" />
      <path d={GLYPHS[kind]} transform="translate(-7.5 -7.5) scale(0.625)" />
    </g>
  );
}

const LIMITS: { kind: LimitKind; key: 'urgent' | 'low' | 'elevated' | 'high'; below: boolean }[] = [
  { kind: 'Urgent', key: 'urgent', below: true },
  { kind: 'Low', key: 'low', below: true },
  { kind: 'Elevated', key: 'elevated', below: false },
  { kind: 'High', key: 'high', below: false },
];
/** Minutos, como botón y dentro de «y cada…». */
const EVERY: [number, string, string][] = [[30, '30 min', '30 min'], [60, '1 hora', 'hora'], [90, '1 h 30', '1 h 30'], [120, '2 horas', '2 horas']];

const Icon = ({ d, size = 22 }: { d: string; size?: number }) => (
  <svg width={size} height={size} viewBox="0 0 24 24" aria-hidden="true" className="alarm-icon"><path d={d} /></svg>
);

// ---------- Los ajustes, como en la pantalla de alarmas de la app ----------

/** Logarítmica, como la de la app: así 54 y 70 quedan tan separados como 180 y 250. */
const place = (mgdl: number) => (Math.log(mgdl / 40) / Math.log(10)) * 100;

/** La barra de glucosa, con una marca donde empieza a sonar cada alarma encendida. */
function Scale({ on }: { on: Settings }) {
  const shown = LIMITS.filter(({ key }) => on[key]);
  const spoken = shown.map(({ kind }) => `${NAMES[kind]} ${on.limits[kind]}`).join(', ');
  return (
    <div className="alarm-scale tnum" role="img" aria-label={spoken ? `Dónde empieza cada alarma: ${spoken}` : 'Ninguna alarma suena por tu glucosa'}>
      <div className="alarm-scale-bar">
        {shown.map(({ kind, below }, i) => {
          const from = !below ? place(on.limits[kind]) : i === 0 ? 0 : place(on.limits[shown[i - 1].kind]);
          const to = below ? place(on.limits[kind]) : shown[i + 1] ? place(on.limits[shown[i + 1].kind]) : 100;
          return <span key={kind} className={`alarm-${kind}`} style={{ left: `${from}%`, width: `calc(${to - from}% - ${to < 100 ? 2 : 0}px)` }} />;
        })}
      </div>
      {shown.map(({ kind }) => (
        <div key={kind} className={`alarm-scale-mark alarm-${kind}`} style={{ left: `${place(on.limits[kind])}%` }}>
          <b>{on.limits[kind]}</b>
          <span><svg width="18" height="18" viewBox="0 0 24 24" aria-hidden="true"><path d={GLYPHS[kind]} /></svg></span>
        </div>
      ))}
    </div>
  );
}

function Label({ kind, name, note }: { kind: Kind; name: string; note: string }) {
  return (
    <>
      <span className={`alarm-tile alarm-${kind}`}><svg width="22" height="22" viewBox="0 0 24 24" aria-hidden="true"><path d={GLYPHS[kind]} /></svg></span>
      <span className="alarm-label tnum"><strong>{name}</strong><small>{note}</small></span>
    </>
  );
}

function SwitchRow({ on, onSwitch, ...label }: { kind: Kind; name: string; note: string; on: boolean; onSwitch: () => void }) {
  return (
    <button type="button" role="switch" aria-checked={on} onClick={onSwitch} className="alarm-option">
      <Label {...label} />
      <span aria-hidden="true" className="alarm-switch" />
    </button>
  );
}

/** Tocar la fila abre su límite; el interruptor va aparte. Encenderla también la abre. */
function LimitRow({ kind, below, on, checked, open, onOpen, onSwitch, onChange }: {
  kind: LimitKind; below: boolean; on: Settings; checked: boolean; open: boolean; onOpen: (open: boolean) => void; onSwitch: () => void; onChange: (next: Partial<Settings>) => void;
}) {
  const value = on.limits[kind];
  const [from, to] = limitRange(kind, on.limits);
  const step = below ? 1 : 5;
  const set = (v: number) => onChange({ limits: { ...on.limits, [kind]: clamp(v, from, to) } });
  const note = `En cuanto ${below ? 'bajas' : 'pasas'} de ${value}${kind === 'Elevated' ? ` y cada ${EVERY.find(([m]) => m === on.every)![2]}` : ''}`;
  const name = `Límite de «${NAMES[kind]}»`;
  return (
    <div>
      <div className="alarm-option">
        <button type="button" aria-expanded={checked && open} disabled={!checked} onClick={() => onOpen(!open)} className="alarm-open">
          <Label kind={kind} name={NAMES[kind]} note={note} />
          {checked && <Icon d="m9 18 6-6-6-6" size={24} />}
        </button>
        <button type="button" role="switch" aria-checked={checked} aria-label={NAMES[kind]} onClick={onSwitch} className="alarm-toggle">
          <span aria-hidden="true" className="alarm-switch" />
        </button>
      </div>
      {checked && open && (
        <div className="alarm-edit">
          <div className="alarm-stepper">
            <button type="button" aria-label={`Menos. ${name}`} disabled={value <= from} onClick={() => set((Math.ceil(value / step) - 1) * step)}><Icon d="M5 12h14" /></button>
            <p className="tnum"><b className="font-display">{value}</b> mg/dL</p>
            <button type="button" aria-label={`Más. ${name}`} disabled={value >= to} onClick={() => set((Math.floor(value / step) + 1) * step)}><Icon d="M12 5v14M5 12h14" /></button>
          </div>
          <input
            type="range" className="alarm-limit" aria-label={name} aria-valuetext={`${value} mg/dL`} min={from} max={to} step={step} value={value}
            style={{ '--part': (value - from) / Math.max(1, to - from) } as CSSProperties} onChange={(e) => set(Number(e.target.value))}
          />
          {kind === 'Elevated' && (
            <div role="group" aria-labelledby="alarm-every">
              <p id="alarm-every">Si sigues alta, vuelve a sonar cada</p>
              <div className="alarm-every">
                {EVERY.map(([m, text]) => <button key={m} type="button" aria-pressed={m === on.every} onClick={() => onChange({ every: m })}>{text}</button>)}
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

// ---------- El ejemplo ----------

/** Con «Baja en camino» encendida y los límites de quien grabó las lecturas: así hay más que ver. */
const START: Settings = { ...DEFAULTS, forecast: true, limits: { ...DEFAULTS.limits, Urgent: 60, Low: 80 } };
const PAD = { left: 8, right: 36, top: 34, bottom: 92 };
const HEIGHT = 400;
const minutes = (n: number) => `${n} ${n === 1 ? 'minuto' : 'minutos'}`;
const times = (n: number) => `${n} ${n === 1 ? 'vez' : 'veces'}`;

/** Abre donde más se ve: a la mitad de la primera alarma larga. */
function opening(rows: Row[], on: Settings) {
  const rings = simulate(rows, on, []).rings;
  const first = rings.find((r) => r.to - r.from > 5) ?? rings[0];
  return first ? Math.min(first.from + 5, rows[rows.length - 1][0]) : 0;
}

export function AlarmPlayground() {
  const [id, setId] = useState('real-deep');
  const [on, setOn] = useState(START);
  const [now, setNow] = useState(() => opening(scenes['real-deep'], START));
  const [silences, setSilences] = useState<number[]>([]);
  const [playing, setPlaying] = useState(false);
  const [open, setOpen] = useState<LimitKind | null>('Low');
  const list = useRef<HTMLDivElement>(null);
  const [ref, width] = useWidth();

  const rows = scenes[id];
  const end = rows[rows.length - 1][0];
  const night = useMemo(() => simulate(rows, on, silences), [rows, on, silences]);
  const moment = night.moments[now];
  const index = rows.findLastIndex((r) => r[0] <= now);
  const reading = rows[Math.max(0, index)];
  const fresh = now - reading[0] <= 10;
  const ring = night.rings.find((r) => now >= r.from && (now < r.to || (now === r.from && r.to === r.from)));

  useEffect(() => {
    if (!playing) return;
    if (now >= end) return setPlaying(false);
    // Va más despacio en cada aviso, para que dé tiempo de silenciarlo
    const timer = setTimeout(() => setNow(now + 1), night.rings.some((r) => r.from === now) ? 1100 : 160);
    return () => clearTimeout(timer);
  }, [playing, now, end, night]);

  // La fila de pestañas se desliza: la elegida queda a la vista, sin mover la página
  useEffect(() => {
    const row = list.current;
    const tab = row?.querySelector<HTMLElement>('[aria-selected="true"]');
    if (row && tab) row.scrollTo({ left: tab.offsetLeft - (row.clientWidth - tab.offsetWidth) / 2 });
  }, [id]);

  const go = (m: number) => {
    setPlaying(false);
    setNow(clamp(m, 0, end));
  };
  const choose = (next: string) => {
    setId(next);
    setSilences([]);
    setPlaying(false);
    setNow(opening(scenes[next], on));
  };
  const onKey = (e: KeyboardEvent) => {
    const i = SCENES.findIndex(([key]) => key === id);
    const to = { ArrowRight: i + 1, ArrowLeft: i - 1, Home: 0, End: SCENES.length - 1 }[e.key];
    if (to === undefined) return;
    e.preventDefault();
    const next = SCENES[(to + SCENES.length) % SCENES.length][0];
    choose(next);
    document.getElementById(`alarm-tab-${next}`)?.focus({ preventScroll: true });
  };
  const play = () => {
    if (now >= end) setNow(0);
    setPlaying(!playing);
  };
  const waiting = moment.ringing ?? moment.pending;
  // Lo que se silenció después de este momento ya no cuenta: aquí cambió la historia
  const silence = () => setSilences([...silences.filter((m) => m < now), now]);
  const change = (next: Partial<Settings>) => setOn({ ...on, ...next });

  const values = rows.map((r) => r[1]);
  const [least, most] = [Math.min(...values), Math.max(...values)];
  const low = Math.max(20, Math.min(least, least < 110 ? on.limits.Urgent : least) - 14);
  const high = Math.max(most, most > 170 ? on.limits.High : 120) + 8;
  const last = end + 20;
  const x = (m: number) => PAD.left + (m / last) * (width - PAD.left - PAD.right);
  const y = (v: number) => PAD.top + ((high - clamp(v, low, high)) / (high - low)) * (HEIGHT - PAD.top - PAD.bottom);
  const floor = HEIGHT - PAD.bottom;
  const lane = HEIGHT - 26;
  const hourly = last > 200 ? 60 : width < 480 ? 30 : 20;
  const marks = Array.from({ length: Math.floor(last / hourly) + 1 }, (_, i) => i * hourly).filter((m) => x(m) < width - PAD.right - 12);
  // Donde faltan lecturas, la línea se corta
  const line = (from: number, to: number) => {
    const runs: [number, number][][] = [];
    rows.forEach(([m, v], i) => {
      if (m < from || m > to) return;
      if (!runs.length || m - rows[i - 1][0] > 16) runs.push([]);
      runs[runs.length - 1].push([x(m), y(v)]);
    });
    return runs.map(path).join('');
  };
  const at = (m: number) => rows.reduce((best, r) => (r[0] <= m ? r : best), rows[0])[1];
  const point = (e: PointerEvent<SVGSVGElement>) => {
    if (e.type === 'pointermove' && e.buttons === 0) return;
    const wanted = ((e.clientX - e.currentTarget.getBoundingClientRect().left - PAD.left) / (width - PAD.left - PAD.right)) * last;
    // Cerca de un aviso, cae justo en él
    const near = night.rings.map((r) => r.from).sort((a, b) => Math.abs(a - wanted) - Math.abs(b - wanted))[0];
    go(Math.round(e.type === 'pointerdown' && near !== undefined && Math.abs(x(near) - x(wanted)) < 9 ? near : wanted));
  };

  const arrow = fresh ? reading[3] : null;
  const ahead = arrow === null ? null : arrow > 0 ? reading[5] : reading[4];
  const trend = !fresh ? `Sin lecturas desde hace ${minutes(now - reading[0])}.`
    : arrow === null ? 'Faltan lecturas para saber hacia dónde va.'
      : `${Math.abs(arrow) < 0.1 ? 'Sin cambio' : `${arrow < 0 ? 'Baja' : 'Sube'} ${number(Math.abs(arrow), 1)} por minuto`}. En media hora: ${number(ahead!)}.`;
  const pauseText = waiting === 'Elevated' ? EVERY.find(([m]) => m === on.every)![1] : '15 min';
  const long = ring && (!ring.again || ring.kind === 'Urgent') && ring.kind !== 'Forecast';
  const [icon, title, detail] = moment.ringing
    ? [GLYPHS[moment.ringing], `Suena: ${NAMES[moment.ringing]}`, ring && long ? `Va en el minuto ${now - ring.from + 1}. Suena hasta 10 si nadie la silencia.` : 'Un aviso corto.']
    : moment.silenced
      ? [STILL.pause, `Silenciada: ${moment.silenced.until - now} min`, 'Antes solo suena si empeora.']
      : moment.pending
        ? moment.turned ? [STILL.back, 'Callada: ya va de vuelta', 'La tendencia cambió.']
          : moment.next === null ? [STILL.calm, 'Callada: está estable', 'Suena otra vez si empeora.']
            : [STILL.pause, `En pausa: ${Math.max(1, moment.next)} min`, 'Nadie respondió. Vuelve a sonar si sigue así.']
        : [STILL.calm, 'Sin alarma', 'Nada que avisar.'];
  const value = reading[1];
  const zone = value < on.limits.Urgent ? 'urgent' : value < on.limits.Low ? 'low' : value > on.limits.High ? 'highest' : value > on.limits.Elevated ? 'high' : 'ok';
  const kinds = [...new Set(night.rings.map((r) => r.kind))];
  const note = SCENES.find(([key]) => key === id)!;
  const rung = night.rings.filter((r) => r.from <= now);
  const loud = rung.reduce((sum, r) => sum + Math.min(r.to, now) - r.from, 0);

  return (
    <figure className="panel chart">
      <div ref={list} role="tablist" aria-label="Ejemplos" className="video-tablist" onKeyDown={onKey}>
        {SCENES.map(([key, name]) => (
          <button key={key} type="button" role="tab" id={`alarm-tab-${key}`} aria-controls="alarm-panel" aria-selected={key === id} tabIndex={key === id ? 0 : -1} onClick={() => choose(key)}>{name}</button>
        ))}
      </div>

      <div role="tabpanel" id="alarm-panel" aria-labelledby={`alarm-tab-${id}`}>
        <p className="chart-note"><strong>{REAL.includes(note) ? 'Lecturas reales.' : 'Ejemplo simulado.'}</strong> {note[2]}</p>

        <div className="alarm-now">
          <div>
            <p className="chart-axis tnum">Minuto {now}</p>
            <p className="alarm-value font-display tnum">{value}</p>
          </div>
          <div className={`alarm-say${moment.ringing ? ` is-ringing alarm-${moment.ringing}` : ''}`}>
            <span key={ring?.from} className="alarm-say-icon"><svg width="26" height="26" viewBox="0 0 24 24" aria-hidden="true"><path d={icon} /></svg></span>
            <p className="tnum"><strong>{title}</strong>{detail}<span>{trend}</span></p>
          </div>
        </div>
        <div className="alarm-actions">
          <button type="button" className={moment.ringing ? 'btn-quiet' : 'btn-primary'} onClick={play}><Icon d={playing ? 'M8 5v14M16 5v14' : 'M7 4.5v15l12-7.5z'} size={20} />{playing ? 'Pausar' : 'Reproducir'}</button>
          <button type="button" className={moment.ringing ? 'btn-primary' : 'btn-quiet'} disabled={!waiting} onClick={silence}><Icon d="M6 16v-5a6 6 0 0 1 12 0v5l1.5 2h-15zM10 21.5h4M4 4l16 17" size={20} />Silenciar {pauseText}</button>
        </div>

        <div className="alarm-stage" data-zone={zone}>
        <div ref={ref}>
          <svg width={width} height={HEIGHT} onPointerMove={point} onPointerDown={point} className="alarm-plot" role="img" aria-label={`${note[1]}. Suena ${times(night.rings.length)}: ${night.rings.map((r) => `${NAMES[r.kind]} en el minuto ${r.from}`).join(', ')}.`}>
            {LIMITS.filter(({ kind, key }) => on[key] && on.limits[kind] > low && on.limits[kind] < high).map(({ kind }) => (
              <g key={kind}>
                <line x1={PAD.left} x2={width - PAD.right} y1={y(on.limits[kind])} y2={y(on.limits[kind])} className="alarm-line" strokeDasharray="2 5" />
                <text x={width - PAD.right + 6} y={y(on.limits[kind]) + 4}>{on.limits[kind]}</text>
                <text x={width - PAD.right} y={y(on.limits[kind]) - 6} textAnchor="end">{NAMES[kind]}</text>
              </g>
            ))}
            {marks.map((m) => <text key={m} x={x(m)} y={floor + 18} textAnchor={m === 0 ? 'start' : 'middle'}>{m === 0 && width >= 480 ? '0 min' : m}</text>)}
            {rung.map((r) => (
              <path key={r.from} d={r.kind === 'Lost' ? `M${x(r.from)} ${y(r.mgdl)}H${x(Math.min(r.to, now))}` : line(r.from, Math.min(r.to, now))} className={`alarm-sound alarm-${r.kind}`} />
            ))}
            <path d={line(0, end)} className="alarm-curve" strokeWidth="2" opacity="0.3" />
            <path d={line(0, now)} className="alarm-curve" strokeWidth="3" />
            <line x1={x(now)} x2={x(now)} y1={PAD.top - 12} y2={HEIGHT - 4} className="alarm-curve" opacity="0.6" />
            {ahead !== null && (
              <path d={`M${x(now)} ${y(value)}L${x(Math.min(now + 30, last))} ${y(value + ((ahead - value) * (Math.min(now + 30, last) - now)) / 30)}`} className="alarm-curve" strokeWidth="2.5" strokeDasharray="1 7" />
            )}
            {rung.map((r) => <Mark key={r.from} kind={r.kind} x={x(r.from)} y={y(at(r.from)) - 20} />)}
            <circle cx={x(now)} cy={y(value)} r="7" className="alarm-dot" />

            <text x={PAD.left} y={lane - 12}>Suena {times(rung.length)}, {minutes(loud)} en total</text>
            <line x1={PAD.left} x2={width - PAD.right} y1={lane + 7} y2={lane + 7} className="alarm-line" opacity="0.5" />
            {night.pauses.map((p) => <rect key={p.from} x={x(p.from)} y={lane + 2} width={Math.max(0, x(Math.min(p.to, end)) - x(p.from))} height="10" rx="3" className="alarm-pause" />)}
            {night.rings.map((r) => <rect key={r.from} x={x(r.from)} y={lane - 2} width={Math.max(4, x(r.to) - x(r.from))} height="18" rx="3" className={`alarm-block alarm-${r.kind}`} opacity={r.from > now ? 0.35 : 1} />)}
          </svg>
        </div>

        </div>

        <input
          type="range" className="alarm-position" aria-label="Momento" aria-valuetext={`Minuto ${now}: ${value} mg/dL. ${title}`}
          min={0} max={end} value={now} onChange={(e) => go(Number(e.target.value))}
        />
        <div className="chart-keys">
          {kinds.map((kind) => (
            <span key={kind} className="alarm-key"><svg width="24" height="24" viewBox="-13 -13 26 26" aria-hidden="true"><Mark kind={kind} /></svg>{NAMES[kind]}</span>
          ))}
          {kinds.length === 0 && <span className="alarm-key">Con estas alarmas no suena nada.</span>}
          {night.pauses.length > 0 && <span className="alarm-key"><span aria-hidden="true" className="alarm-pause-key" />Silenciada</span>}
          {silences.length > 0 && <button type="button" className="alarm-link" onClick={() => setSilences([])}>Quitar los silencios</button>}
        </div>
      </div>

      <div className="alarm-settings-head">
        <p className="font-display">Alarmas</p>
        <button type="button" className="alarm-link" onClick={() => setOn(START)} disabled={on === START}>Restablecer</button>
      </div>
      <p className="chart-axis">Empieza con «Baja» en 80 y «Muy baja» en 60. La app trae 70 y 54, y «Baja en camino» apagada.</p>
      <div className="alarm-card"><Scale on={on} /></div>
      <div className="alarm-groups">
        <div role="group" aria-labelledby="alarm-glucose">
          <p id="alarm-glucose" className="alarm-group">Glucosa</p>
          <div className="alarm-card">
            {LIMITS.map(({ kind, key, below }) => (
              <LimitRow
                key={kind} kind={kind} below={below} on={on} checked={on[key]} open={open === kind} onChange={change}
                onOpen={(next) => setOpen(next ? kind : null)}
                onSwitch={() => { change({ [key]: !on[key] }); setOpen(on[key] ? null : kind); }}
              />
            ))}
          </div>
        </div>
        <div role="group" aria-labelledby="alarm-other">
          <p id="alarm-other" className="alarm-group">Otros avisos</p>
          <div className="alarm-card">
            <SwitchRow kind="Lost" name={NAMES.Lost} on={on.lost} onSwitch={() => change({ lost: !on.lost })} note="Si pasan 15 min sin lecturas" />
            <SwitchRow kind="Forecast" name={NAMES.Forecast} on={on.forecast} onSwitch={() => change({ forecast: !on.forecast })} note={`Si vas bajando y en media hora estarías por debajo de ${on.limits.Low} mg/dL`} />
            <SwitchRow kind="Rising" name="Cambio rápido" on={on.rate} onSwitch={() => change({ rate: !on.rate })} note="Si sube o baja 3 mg/dL por minuto o más" />
          </div>
        </div>
      </div>
    </figure>
  );
}
