import { useEffect, useMemo, useState, type PointerEvent } from 'react';
import data from '../data/alarms.json';
import { DEFAULTS, limitRange, simulate, type Kind, type LimitKind, type Row, type Settings } from '../lib/alarms';
import { clamp, Grid, Moment, number, PAD, path, useWidth } from './ModelCharts';

const scenes = data as unknown as Record<string, Row[]>;

const REAL: [string, string, string][] = [
  ['real-deep', 'Baja hasta 28', 'Baja poco a poco durante casi dos horas. Así sonaría si nadie atiende la alarma.'],
  ['real-fast', 'Bajada rápida', 'Pierde unos 2 mg/dL por minuto. Mira cómo los avisos se juntan conforme se acerca.'],
  ['real-bounce', 'Baja, se frena y vuelve a bajar', 'Se queda un rato entre 85 y 75 antes de bajar del todo.'],
];
const MADE: [string, string, string][] = [
  ['fast', 'Rápida y se recupera', 'En cuanto empieza a subir, deja de repetirse.'],
  ['slow', 'Bajada lenta', 'Baja menos de 1 mg/dL por minuto: «Baja en camino» avisa tarde o no avisa, pero «Baja» se repite mientras siga.'],
  ['false', 'Falsa alarma', 'Iba directo a una baja y se detuvo sola en 80. Es el precio de avisar con tiempo.'],
  ['low', 'Estable en 65', 'Suena al cruzar el límite. Después no cambia nada, así que no insiste.'],
  ['urgent', 'Estable en 49', 'Tampoco cambia, pero por debajo de «Muy baja» se recuerda cada 30 minutos.'],
  ['meal', 'Subida al comer', 'Pasa de 250 y baja sola. Enciende «Alta» para ver la diferencia.'],
  ['high', 'Alta durante horas', 'Se queda en 285. Se recuerda cada 2 horas, o cada hora si sigue subiendo.'],
  ['gap', 'El sensor calla', 'Pasa casi una hora sin lecturas.'],
];

const NAMES: Record<Kind, string> = {
  Urgent: 'Muy baja', Low: 'Baja', Forecast: 'Baja en camino', Elevated: 'Alta', High: 'Muy alta', Falling: 'Bajando rápido', Rising: 'Subiendo rápido', Lost: 'Sensor sin señal',
};
/** El dibujo de cada alarma, en un cuadro de 12 centrado en 0. */
const GLYPHS: Record<Kind, string> = {
  Urgent: 'M0 -4.2V0.8M0 3.9V4', High: 'M0 -4.2V0.8M0 3.9V4',
  Low: 'M0 -3.8V3.6M-3.2 0.6L0 3.8L3.2 0.6', Elevated: 'M0 3.8V-3.6M-3.2 -0.6L0 -3.8L3.2 -0.6',
  Forecast: 'M-3.4 -3L3 3M3.2 -1.2V3.2H-1.2', Falling: 'M-3 -3.6L0 -0.6L3 -3.6M-3 0.6L0 3.6L3 0.6', Rising: 'M-3 3.6L0 0.6L3 3.6M-3 -0.6L0 -3.6L3 -0.6',
  Lost: 'M-3 -3L3 3M3 -3L-3 3',
};

function Mark({ kind, x = 0, y = 0, faded }: { kind: Kind; x?: number; y?: number; faded?: boolean }) {
  return (
    <g transform={`translate(${x.toFixed(1)} ${y.toFixed(1)})`} className={`alarm-mark alarm-${kind}`} opacity={faded ? 0.5 : 1}>
      <circle r="8.5" />
      <path d={GLYPHS[kind]} />
    </g>
  );
}

const LIMITS: { kind: LimitKind; key: 'urgent' | 'low' | 'elevated' | 'high'; below: boolean }[] = [
  { kind: 'Urgent', key: 'urgent', below: true },
  { kind: 'Low', key: 'low', below: true },
  { kind: 'Elevated', key: 'elevated', below: false },
  { kind: 'High', key: 'high', below: false },
];
const EVERY: [number, string][] = [[30, '30 min'], [60, '1 hora'], [90, '1 h 30'], [120, '2 horas']];

function Setting({ kind, name, note, on, onSwitch, children }: { kind: Kind; name: string; note: string; on: boolean; onSwitch: () => void; children?: React.ReactNode }) {
  return (
    <div className="alarm-setting">
      <button type="button" role="switch" aria-checked={on} onClick={onSwitch}>
        <svg width="24" height="24" viewBox="-12 -12 24 24" aria-hidden="true"><Mark kind={kind} faded={!on} /></svg>
        <span className="min-w-0 flex-1">
          <strong>{name}</strong>
          <small className="tnum">{note}</small>
        </span>
        <span aria-hidden="true" className="alarm-switch" />
      </button>
      {on && children}
    </div>
  );
}

/** Con «Baja en camino» encendida: en la app viene apagada, pero es la que más hay que ver. */
const START: Settings = { ...DEFAULTS, forecast: true };
const minutes = (n: number) => `${n} ${n === 1 ? 'minuto' : 'minutos'}`;

export function AlarmPlayground() {
  const [id, setId] = useState('real-deep');
  const [on, setOn] = useState(START);
  const [now, setNow] = useState(0);
  const [silences, setSilences] = useState<number[]>([]);
  const [playing, setPlaying] = useState(false);
  const [stops, setStops] = useState(true);
  const [halted, setHalted] = useState(false);
  const [ref, width] = useWidth();

  const rows = scenes[id];
  const end = rows[rows.length - 1][0];
  const night = useMemo(() => simulate(rows, on, silences), [rows, on, silences]);
  const moment = night.moments[now];
  const reading = rows.reduce((best, r) => (r[0] <= now ? r : best), rows[0]);

  useEffect(() => {
    if (!playing) return;
    if (now >= end) return setPlaying(false);
    const timer = setTimeout(() => {
      setNow(now + 1);
      if (stops && night.rings.some((r) => r.from === now + 1)) {
        setPlaying(false);
        setHalted(true);
      }
    }, 110);
    return () => clearTimeout(timer);
  }, [playing, now, end, stops, night]);

  const go = (m: number) => {
    setPlaying(false);
    setHalted(false);
    setNow(clamp(m, 0, end));
  };
  const choose = (next: string) => {
    setId(next);
    setSilences([]);
    go(0);
  };
  const play = () => {
    setHalted(false);
    if (now >= end) setNow(0);
    setPlaying(!playing);
  };
  const waiting = moment.ringing ?? moment.pending;
  const silence = () => {
    // Lo que se silenció después de este momento ya no cuenta: aquí cambió la historia
    setSilences([...silences.filter((m) => m < now), now]);
    if (halted) play();
  };
  const change = (next: Partial<Settings>) => setOn({ ...on, ...next });

  const height = 300;
  const values = rows.map((r) => r[1]);
  const [least, most] = [Math.min(...values), Math.max(...values)];
  const low = Math.max(20, Math.floor((Math.min(least, least < 100 ? on.limits.Urgent : most > 170 && on.elevated ? on.limits.Elevated : least) - 14) / 20) * 20);
  const high = Math.ceil((Math.max(most, most > 170 ? on.limits.High : 120) + 16) / 20) * 20;
  const x = (m: number) => PAD.left + (m / end) * (width - PAD.left - PAD.right);
  const y = (v: number) => PAD.top + ((high - clamp(v, low, high)) / (high - low)) * (height - PAD.top - PAD.bottom);
  const gridStep = high - low > 140 ? 40 : 20;
  const ticks = Array.from({ length: Math.floor(high / gridStep) + 1 }, (_, i) => i * gridStep).filter((t) => t >= low && t <= high);
  const hourly = end > 200 || width < 480 ? 60 : 30;
  const marks = Array.from({ length: Math.floor(end / hourly) + 1 }, (_, i) => i * hourly).filter((m) => m === end || end - m > hourly / 4);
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
    const wanted = ((e.clientX - e.currentTarget.getBoundingClientRect().left - PAD.left) / (width - PAD.left - PAD.right)) * end;
    // Cerca de un aviso, cae justo en él
    const near = night.rings.map((r) => r.from).sort((a, b) => Math.abs(a - wanted) - Math.abs(b - wanted))[0];
    go(Math.round(e.type === 'pointerdown' && near !== undefined && Math.abs(x(near) - x(wanted)) < 9 ? near : wanted));
  };

  const pauseText = waiting === 'Elevated' ? EVERY.find(([m]) => m === on.every)![1] : '15 min';
  const [title, detail] = moment.ringing
    ? [`Suena «${NAMES[moment.ringing]}»`, 'Silénciala si ya la atendiste, o deja que siga.']
    : moment.pending
      ? [
          `Nadie atendió «${NAMES[moment.pending]}»`,
          moment.turned ? 'Ya va de vuelta: no se repite.'
            : moment.next === null ? 'No empeora: no se repite.'
              : `Si sigue así, suena otra vez en ${minutes(Math.max(1, moment.next))}.`,
        ]
      : moment.silenced
        ? [`Silenciada hasta el minuto ${moment.silenced.until}`, 'Antes solo suena si empeora.']
        : ['No hay alarmas pendientes', now === 0 ? 'Toca Reproducir o mueve el momento.' : moment.next !== null && !moment.turned ? `Si sigue así, suena en ${minutes(Math.max(1, moment.next))}.` : 'La siguiente suena si algo cambia.'];
  const kinds = [...new Set(night.rings.map((r) => r.kind))];
  const note = [...REAL, ...MADE].find(([key]) => key === id)!;

  return (
    <figure className="panel chart">
      {([['Lecturas reales', REAL], ['Ejemplos simulados', MADE]] as const).map(([label, options]) => (
        <div key={label} role="group" aria-label={label} className="mb-3">
          <p className="chart-axis">{label}</p>
          <div className="flex flex-wrap gap-2">
            {options.map(([key, name]) => (
              <button key={key} type="button" aria-pressed={key === id} onClick={() => choose(key)} className="chart-choice">{name}</button>
            ))}
          </div>
        </div>
      ))}
      <p className="chart-note">{note[2]}</p>

      <div className="chart-keys">
        {kinds.map((kind) => (
          <span key={kind} className="inline-flex items-center gap-2">
            <svg width="20" height="20" viewBox="-10 -10 20 20" aria-hidden="true"><Mark kind={kind} /></svg>
            {NAMES[kind]}
          </span>
        ))}
        {kinds.length === 0 && <span>Con estas alarmas no suena nada.</span>}
        {night.pauses.length > 0 && <span className="inline-flex items-center gap-2"><span aria-hidden="true" className="alarm-pause-key" />Silenciada</span>}
      </div>

      <div ref={ref}>
        <p className="chart-axis">Glucosa, mg/dL. La línea gruesa es el tiempo que suena</p>
        <svg width={width} height={height} onPointerMove={point} onPointerDown={point} className="chart-plot" role="img" aria-label={`${note[1]}. Suena ${night.rings.length} veces: ${night.rings.map((r) => `${NAMES[r.kind]} en el minuto ${r.from}`).join(', ')}.`}>
          <Grid ticks={ticks} y={y} width={width} />
          {LIMITS.filter(({ kind, key }) => on[key] && on.limits[kind] > low && on.limits[kind] < high).map(({ kind, below }) => (
            <g key={kind}>
              <line x1={PAD.left} x2={width - PAD.right} y1={y(on.limits[kind])} y2={y(on.limits[kind])} stroke="var(--muted)" strokeWidth="1.5" strokeDasharray="6 4" />
              <text x={PAD.left + 6} y={y(on.limits[kind]) + (below ? 14 : -6)} className="chart-tick">{NAMES[kind]}: {on.limits[kind]}</text>
            </g>
          ))}
          <path d={line(now, end)} fill="none" stroke="var(--chart-later)" strokeWidth="2" strokeLinejoin="round" strokeLinecap="round" />
          <path d={line(0, now)} fill="none" stroke="var(--ink)" strokeWidth="2" strokeLinejoin="round" strokeLinecap="round" />
          {night.rings.map((r) => (
            <path key={r.from} d={r.kind === 'Lost' ? `M${x(r.from)} ${y(r.mgdl)}H${x(r.to)}` : line(r.from, r.to)} className={`alarm-sound alarm-${r.kind}`} opacity={r.from > now ? 0.35 : 0.8} />
          ))}
          {night.pauses.map((p) => {
            const [left, right] = [x(p.from), x(Math.min(p.to, end))];
            return (
              <g key={p.from}>
                <rect x={left} y={PAD.top - 8} width={right - left} height={height - PAD.top - PAD.bottom + 8} className="alarm-pause" />
                {right - left > 74 && <text x={(left + right) / 2} y={PAD.top + 7} textAnchor="middle" className="alarm-pause-text">Silenciada</text>}
              </g>
            );
          })}
          <line x1={x(now)} x2={x(now)} y1={PAD.top - 8} y2={height - PAD.bottom} stroke="var(--muted)" />
          <circle cx={x(now)} cy={y(reading[1])} r="5" fill="var(--ink)" stroke="var(--surface)" strokeWidth="2" />
          {night.rings.map((r) => <Mark key={r.from} kind={r.kind} x={x(r.from)} y={y(at(r.from)) - 15} faded={r.from > now} />)}
          {marks.map((m) => (
            <text key={m} x={x(m)} y={height - 6} textAnchor={m === 0 ? 'start' : m === end ? 'end' : 'middle'} className="chart-tick">{m === 0 ? '0 min' : m}</text>
          ))}
        </svg>
      </div>

      <Moment value={now} min={0} max={end} step={1} text={`Minuto ${now}: ${reading[1]} mg/dL. ${title}`} onChange={go} />

      <div className="alarm-status" data-kind={moment.ringing ?? undefined}>
        <svg width="40" height="40" viewBox="-10 -10 20 20" aria-hidden="true">{waiting ? <Mark kind={waiting} /> : <circle r="3" fill="currentColor" />}</svg>
        <p className="tnum">
          <strong>{title}</strong>
          <span>{detail}</span>
          <span>Minuto {now}: {reading[1]} mg/dL{reading[3] !== null && now - reading[0] <= 10 && `, ${Math.abs(reading[3]) < 0.1 ? 'sin cambio' : `${reading[3] < 0 ? 'bajando' : 'subiendo'} ${number(Math.abs(reading[3]), 1)} por minuto`}`}</span>
        </p>
      </div>
      <div className="alarm-actions">
        <button type="button" className="btn-quiet" onClick={play}>{playing ? 'Pausar' : halted ? 'Dejar que siga' : 'Reproducir'}</button>
        <button type="button" className="btn-primary" disabled={!waiting} onClick={silence}>Silenciar {pauseText}</button>
        {silences.length > 0 && <button type="button" className="btn-quiet" onClick={() => setSilences([])}>Quitar los silencios</button>}
        <label>
          <input type="checkbox" checked={stops} onChange={(e) => setStops(e.target.checked)} />
          Detenerse en cada alarma
        </label>
      </div>

      <div className="alarm-settings-head">
        <p>Alarmas encendidas</p>
        <button type="button" onClick={() => setOn(START)} disabled={on === START}>Restablecer</button>
      </div>
      <div className="alarm-settings">
        {LIMITS.map(({ kind, key, below }) => {
          const [from, to] = limitRange(kind, on.limits);
          return (
            <Setting
              key={kind} kind={kind} name={NAMES[kind]} on={on[key]} onSwitch={() => change({ [key]: !on[key] })}
              note={`En cuanto ${below ? 'bajas' : 'pasas'} de ${on.limits[kind]}${kind === 'Elevated' ? ` y cada ${EVERY.find(([m]) => m === on.every)![1]}` : ''}`}
            >
              <input
                type="range" className="alarm-limit" aria-label={`Límite de ${NAMES[kind]}`} aria-valuetext={`${on.limits[kind]} mg/dL`}
                min={from} max={to} step={below ? 1 : 5} value={on.limits[kind]}
                onChange={(e) => change({ limits: { ...on.limits, [kind]: Number(e.target.value) } })}
              />
              {kind === 'Elevated' && (
                <div role="group" aria-label="Repetir cada" className="alarm-every">
                  {EVERY.map(([m, text]) => <button key={m} type="button" aria-pressed={m === on.every} onClick={() => change({ every: m })}>{text}</button>)}
                </div>
              )}
            </Setting>
          );
        })}
        <Setting kind="Forecast" name={NAMES.Forecast} on={on.forecast} onSwitch={() => change({ forecast: !on.forecast })} note={`Si en media hora estarías por debajo de ${on.limits.Low}`} />
        <Setting kind="Rising" name="Cambio rápido" on={on.rate} onSwitch={() => change({ rate: !on.rate })} note="Si sube o baja 3 por minuto o más" />
        <Setting kind="Lost" name={NAMES.Lost} on={on.lost} onSwitch={() => change({ lost: !on.lost })} note="Si pasan 15 min sin lecturas" />
      </div>

      <details className="chart-data">
        <summary>Ver las alarmas en una tabla</summary>
        <div className="chart-scroll">
          <table>
            <thead><tr><th>Minuto</th><th>Alarma</th><th>mg/dL</th><th>Sonó</th></tr></thead>
            <tbody>
              {night.rings.map((r) => (
                <tr key={r.from} className="tnum">
                  <td>{r.from}</td>
                  <td>{NAMES[r.kind]}{r.again && ', se repite'}</td>
                  <td>{r.mgdl}</td>
                  <td>{r.silenced ? 'Hasta silenciarla' : r.to - r.from < 1 ? 'Menos de 1 min' : `${r.to - r.from} min`}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </figure>
  );
}
