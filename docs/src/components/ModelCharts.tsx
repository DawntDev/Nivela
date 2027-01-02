import { useEffect, useId, useRef, useState, type PointerEvent, type ReactNode } from 'react';
import data from '../data/models.json';

/** Lo que se estimó para un momento: valor, y entre qué dos valores queda su margen. */
type Said = number[];

interface Film {
  id: string;
  /** Minuto del día en que empieza. */
  start: number;
  readings: number[][];
  /** Primer minuto con predicción; después hay una cada 5. */
  first: number;
  said: Record<string, Said[][]>;
  /** Minutos en los que sonaría «Baja en camino». */
  rings: number[];
}

type Model = 'g30' | 'g120' | 'el30';

const MODELS: Record<Model, { name: string; color: string }> = {
  g30: { name: 'NV-G30', color: 'var(--chart-blue)' },
  g120: { name: 'NV-G120', color: 'var(--chart-amber)' },
  el30: { name: 'NV-EL30', color: 'var(--chart-red)' },
};

export const PAD = { left: 46, right: 14, top: 14, bottom: 26 };

/** El ancho real de la gráfica: así las letras miden lo mismo en el teléfono y en la computadora. */
export function useWidth() {
  const ref = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(680);
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const watch = new ResizeObserver(() => setWidth(Math.max(260, el.clientWidth)));
    watch.observe(el);
    return () => watch.disconnect();
  }, []);
  return [ref, width] as const;
}

export const path = (points: [number, number][]) => points.map(([x, y], i) => `${i ? 'L' : 'M'}${x.toFixed(1)} ${y.toFixed(1)}`).join('');
export const clamp = (v: number, low: number, high: number) => Math.min(high, Math.max(low, v));
export const number = (v: number, digits = 0) => v.toFixed(digits).replace('.', ',').replace('-', '−');

function Choices({ label, options, value, onChange }: { label: string; options: [string, string][]; value: string; onChange: (id: string) => void }) {
  return (
    <div role="group" aria-label={label} className="flex flex-wrap gap-2">
      {options.map(([id, text]) => (
        <button key={id} type="button" aria-pressed={id === value} onClick={() => onChange(id)} className="chart-choice">
          {text}
        </button>
      ))}
    </div>
  );
}

function Key({ color, dashed, area, children }: { color: string; dashed?: boolean; area?: boolean; children: ReactNode }) {
  return (
    <span className="inline-flex items-center gap-2">
      <svg width="22" height="10" aria-hidden="true">
        {area && <rect width="22" height="10" rx="3" fill={color} opacity="0.18" />}
        <line x1="1" x2="21" y1="5" y2="5" stroke={color} strokeWidth="2" strokeLinecap="round" strokeDasharray={dashed ? '1 5' : undefined} />
      </svg>
      {children}
    </span>
  );
}

export function Moment({ value, min, max, step, text, onChange }: { value: number; min: number; max: number; step: number; text: string; onChange: (v: number) => void }) {
  const id = useId();
  return (
    <div className="mt-3">
      <label htmlFor={id} className="text-sm font-semibold" style={{ color: 'var(--ink)' }}>
        Mueve el momento
      </label>
      <input
        id={id}
        type="range"
        min={min}
        max={max}
        step={step}
        value={value}
        aria-valuetext={text}
        onChange={(e) => onChange(Number(e.target.value))}
        className="chart-range"
      />
    </div>
  );
}

/** Rayas horizontales con su cifra a la izquierda. */
export function Grid({ ticks, y, width, format = String }: { ticks: number[]; y: (v: number) => number; width: number; format?: (v: number) => string }) {
  return (
    <>
      {ticks.map((t) => (
        <g key={t}>
          <line x1={PAD.left} x2={width - PAD.right} y1={y(t)} y2={y(t)} stroke="var(--border)" />
          <text x={PAD.left - 8} y={y(t) + 4} textAnchor="end" className="chart-tick">
            {format(t)}
          </text>
        </g>
      ))}
    </>
  );
}

// ---------- NV-T ----------

const ARROWS: [string, string][] = [
  ['⇊', 'bajando muy rápido'],
  ['↓', 'bajando rápido'],
  ['↘', 'bajando'],
  ['→', 'estable'],
  ['↗', 'subiendo'],
  ['↑', 'subiendo rápido'],
  ['⇈', 'subiendo muy rápido'],
];

/** Los mismos cortes que `trendOf`: 1, 2 y 3 mg/dL por minuto. */
function arrowOf(rate: number | null) {
  if (rate === null) return null;
  const size = Math.min(3, Math.floor(Math.abs(rate)));
  return ARROWS[3 + Math.sign(rate) * size];
}

const ARROW_CASES: Record<string, { name: string; note: string; now: number }> = {
  bump: { name: 'Un bache del sensor', note: 'La glucosa casi no cambia, pero el sensor baja y sube de golpe en unos minutos.', now: 39 },
  meal: { name: 'Una subida rápida', note: 'Después de comer. Las dos flechas suben, pero NV-T no va y viene.', now: 42 },
  gentle: { name: 'Una subida lenta', note: 'El ritmo ronda 1 mg/dL por minuto, justo donde cambia la flecha. Una salta; la otra gira una vez y vuelve.', now: 31 },
  turn: { name: 'Sube y se da la vuelta', note: 'Aquí se ve lo que cuesta el suavizado: NV-T tarda unos minutos más en girar hacia abajo.', now: 47 },
  low: { name: 'Una bajada hacia 60', note: 'Por debajo de 100 mg/dL, NV-T da más peso a lo último si la bajada se acelera.', now: 46 },
  five: { name: 'Sensor de cada 5 min', note: 'La misma subida rápida con una lectura cada 5 minutos: la flecha cuenta lo mismo.', now: 9 },
  gap: { name: 'Un hueco sin lecturas', note: 'El sensor calla 24 minutos. Al volver, NV-T espera 10 minutos de lecturas antes de enseñar una flecha.', now: 25 },
};

const arrowFilms = data.arrow as { id: string; rows: (number | null)[][] }[];

function changes(rows: (number | null)[][], column: number) {
  const arrows = rows.map((r) => arrowOf(r[column])?.[0]);
  return arrows.filter((a, i) => i > 0 && a !== arrows[i - 1]).length;
}

export function ArrowChart() {
  const [id, setId] = useState('bump');
  const [now, setNow] = useState(ARROW_CASES.bump.now);
  const [ref, width] = useWidth();
  const film = arrowFilms.find((f) => f.id === id)!;
  const rows = film.rows;
  const last = rows.length - 1;
  const end = rows[last][0]!;
  const [minute, mgdl, raw, steady] = rows[now] as [number, number, number | null, number | null];

  const values = rows.map((r) => r[1]!);
  const low = Math.floor((Math.min(...values) - 8) / 20) * 20;
  const high = Math.ceil((Math.max(...values) + 8) / 20) * 20;
  const [top, bottom] = [150, 190];
  const x = (m: number) => PAD.left + (m / end) * (width - PAD.left - PAD.right);
  const y = (v: number) => PAD.top + ((high - v) / (high - low)) * (top - PAD.top - 8);
  const rateY = (v: number) => 10 + ((4.5 - clamp(v, -4.5, 4.5)) / 9) * (bottom - 10 - PAD.bottom);
  // Donde faltan lecturas, la línea se corta
  const line = (column: number, to: (v: number) => number) =>
    rows
      .flatMap((r, i) => {
        if (r[column] === null) return [];
        const before = rows[i - 1];
        const starts = !before || before[column] === null || r[0]! - before[0]! > 16;
        return [`${starts ? 'M' : 'L'}${x(r[0]!).toFixed(1)} ${to(r[column]!).toFixed(1)}`];
      })
      .join('');
  const glucoseTicks = Array.from({ length: (high - low) / 20 + 1 }, (_, i) => low + i * 20).filter((_, i, all) => all.length < 6 || i % 2 === 0);

  const point = (e: PointerEvent<SVGSVGElement>) => {
    if (e.pointerType === 'touch' && e.type === 'pointermove' && e.buttons === 0) return;
    const at = (e.clientX - e.currentTarget.getBoundingClientRect().left - PAD.left) / (width - PAD.left - PAD.right);
    const wanted = at * end;
    setNow(rows.reduce((best, r, i) => (Math.abs(r[0]! - wanted) < Math.abs(rows[best][0]! - wanted) ? i : best), 0));
  };
  const choose = (next: string) => {
    setId(next);
    setNow(ARROW_CASES[next].now);
  };
  const both: [string, string, number | null, number][] = [
    ['Comparar con 5 min antes', 'var(--muted)', raw, 2],
    ['NV-T', 'var(--chart-green)', steady, 3],
  ];

  return (
    <figure className="panel chart">
      <Choices label="Ejemplo" value={id} onChange={choose} options={arrowFilms.map((f) => [f.id, ARROW_CASES[f.id].name])} />
      <p className="chart-note">{ARROW_CASES[id].note}</p>

      <div className="grid gap-3 sm:grid-cols-2">
        {both.map(([name, color, rate, column]) => (
          <div key={name} className="panel-subtle flex items-center gap-4 px-4 py-3">
            <span aria-hidden="true" className="chart-arrow">
              {arrowOf(rate)?.[0] ?? '–'}
            </span>
            <span className="min-w-0 text-sm leading-snug" style={{ color: 'var(--muted)' }}>
              <span className="flex items-center gap-2 font-semibold" style={{ color: 'var(--ink)' }}>
                <span aria-hidden="true" className="h-0.5 w-4 shrink-0 rounded-full" style={{ backgroundColor: color }} />
                {name}
              </span>
              <span className="tnum block">
                {rate === null ? 'sin flecha: faltan lecturas' : `${arrowOf(rate)![1]}, ${number(rate, 1)} por min`}
              </span>
              <span className="tnum block">Cambió {changes(rows, column)} {changes(rows, column) === 1 ? 'vez' : 'veces'} en {end} min</span>
            </span>
          </div>
        ))}
      </div>

      <div ref={ref} className="mt-4">
        <p className="chart-axis">Glucosa, mg/dL</p>
        <svg width={width} height={top} onPointerMove={point} onPointerDown={point} className="chart-plot" role="img" aria-label={`Glucosa del ejemplo «${ARROW_CASES[id].name}»: entre ${Math.min(...values)} y ${Math.max(...values)} mg/dL en ${end} minutos.`}>
          <Grid ticks={glucoseTicks} y={y} width={width} />
          <path d={line(1, y)} fill="none" stroke="var(--ink)" strokeWidth="2" strokeLinejoin="round" strokeLinecap="round" />
          <line x1={x(minute)} x2={x(minute)} y1={PAD.top - 6} y2={top} stroke="var(--muted)" />
          <circle cx={x(minute)} cy={y(mgdl)} r="5" fill="var(--ink)" stroke="var(--surface)" strokeWidth="2" />
        </svg>
        <p className="chart-axis" style={{ marginTop: '1rem' }}>Ritmo, mg/dL por minuto. Cada raya es un cambio de flecha</p>
        <svg width={width} height={bottom} onPointerMove={point} onPointerDown={point} className="chart-plot" role="img" aria-label="Ritmo que usa cada flecha a lo largo del ejemplo. El de NV-T se mueve menos.">
          <Grid ticks={[-3, -2, -1, 1, 2, 3]} y={rateY} width={width} format={(v) => number(v)} />
          <path d={line(2, rateY)} fill="none" stroke="var(--muted)" strokeWidth="2" strokeLinejoin="round" opacity="0.55" />
          <path d={line(3, rateY)} fill="none" stroke="var(--chart-green)" strokeWidth="2" strokeLinejoin="round" />
          <line x1={x(minute)} x2={x(minute)} y1="0" y2={bottom - PAD.bottom} stroke="var(--muted)" />
          {raw !== null && <circle cx={x(minute)} cy={rateY(raw)} r="5" fill="var(--muted)" stroke="var(--surface)" strokeWidth="2" />}
          {steady !== null && <circle cx={x(minute)} cy={rateY(steady)} r="5" fill="var(--chart-green)" stroke="var(--surface)" strokeWidth="2" />}
          {[0, 15, 30, 45, 60, 75].map((m) => (
            <text key={m} x={x(m)} y={bottom - 6} textAnchor={m === 0 ? 'start' : m === end ? 'end' : 'middle'} className="chart-tick">
              {m === 0 ? '0 min' : m}
            </text>
          ))}
        </svg>
      </div>

      <Moment value={now} min={0} max={last} step={1} text={`Minuto ${minute}: ${mgdl} mg/dL`} onChange={setNow} />
      <p className="chart-read tnum" aria-live="off">
        Minuto {minute}: <strong>{mgdl} mg/dL</strong>
      </p>
      <details className="chart-data">
        <summary>Ver los datos</summary>
        <div className="chart-scroll">
          <table>
            <thead>
              <tr><th>Minuto</th><th>mg/dL</th><th>5 min antes</th><th>NV-T</th></tr>
            </thead>
            <tbody>
              {rows.filter((r) => r[0]! % 5 === 0).map((r) => (
                <tr key={r[0]} className="tnum">
                  <td>{r[0]}</td>
                  <td>{r[1]}</td>
                  {[r[2], r[3]].map((v, i) => (
                    <td key={i}>{v === null ? 'Sin flecha' : `${number(v, 1)} ${arrowOf(v)?.[0]}`}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </figure>
  );
}

// ---------- NV-G30, NV-G120 y NV-EL30 ----------

interface Scene {
  models: Model[];
  /** A cuántos minutos se compara con lo que pasó. */
  ahead: number;
  clock?: boolean;
  limit?: number;
  cases: Record<string, { name: string; note: string; now: number }>;
}

const SCENES: Record<Model, Scene> = {
  g30: {
    models: ['g30'],
    ahead: 30,
    cases: {
      rise: { name: 'Subida al comer', note: 'Al empezar a subir se queda corta: no sabe que comiste. Después se acerca.', now: 75 },
      brakes: { name: 'La subida se frena', note: 'La glucosa sigue subiendo, pero cada vez menos. La línea lo nota y se aplana antes del pico.', now: 90 },
      steady: { name: 'Sin comer', note: 'Con la glucosa tranquila es cuando mejor acierta.', now: 90 },
      high: { name: 'Alta y quieta', note: 'La línea baja hacia el promedio del día, pero la glucosa sigue arriba. Es su fallo típico cuando algo te mantiene alto.', now: 90 },
      fall: { name: 'Bajada rápida', note: 'Ve la bajada, pero no sabe cuándo termina.', now: 85 },
      under: { name: 'Baja hasta 64 y se recupera', note: 'Mientras baja, la línea nunca sube, aunque muchas bajas se recuperen. Por eso aquí se queda plana.', now: 95 },
      noisy: { name: 'Sensor con saltos', note: 'Las lecturas brincan sin una tendencia clara. La línea se mueve con ellas: fíjate más en el margen.', now: 110 },
    },
  },
  g120: {
    models: ['g30', 'g120'],
    ahead: 60,
    clock: true,
    cases: {
      breakfast: { name: 'Desayuno hacia las 8:00', note: 'Lleva 29 días viendo desayunos a esa hora, así que espera la subida antes de que se note.', now: 60 },
      lunch: { name: 'Hoy comió más tarde', note: 'Suele comer hacia las 14:00. Hoy se retrasó, y NV-G120 espera la subida antes de tiempo.', now: 60 },
      fasting: { name: 'Hoy no desayunó', note: 'NV-G120 espera un desayuno que no llega. Lo que suele pasar no siempre pasa.', now: 50 },
      beginner: { name: 'Con 2 días de historial', note: 'El mismo desayuno del primer ejemplo. Con tan pocos días lo espera, pero se queda más corto.', now: 60 },
      night: { name: 'Madrugada', note: 'Si a esa hora no sueles comer, las dos dicen casi lo mismo.', now: 120 },
    },
  },
  el30: {
    models: ['g30', 'el30'],
    ahead: 30,
    limit: 70,
    cases: {
      fast: { name: 'Bajada rápida', note: 'NV-EL30 cruza el límite y bajas más de 1 mg/dL por minuto: la alarma suena.', now: 90 },
      slow: { name: 'Bajada lenta', note: 'NV-EL30 también cruza el límite, pero bajas menos de 1 por minuto: la alarma no suena.', now: 130 },
      above: { name: 'Rápida, pero desde 260', note: 'Baja igual de rápido que la primera, pero en 30 minutos no llegaría al límite: no suena.', now: 90 },
      stops: { name: 'Se detiene sola', note: 'La alarma suena y la bajada se detiene poco antes del límite. Es el precio de avisar con tiempo.', now: 90 },
    },
  },
};

export function ForecastChart({ model }: { model: Model }) {
  const scene = SCENES[model];
  const films = data[model] as unknown as Film[];
  const [id, setId] = useState(films[0].id);
  const [now, setNow] = useState(scene.cases[films[0].id].now);
  const [ref, width] = useWidth();
  const film = films.find((f) => f.id === id)!;
  const values = new Map(film.readings.map(([m, v]) => [m, v]));
  const end = film.readings[film.readings.length - 1][0];
  const latest = end - scene.ahead;
  const at = (now - film.first) / 5;

  const height = 270;
  const all = [...values.values(), scene.limit ?? 70];
  const low = Math.max(20, Math.floor((Math.min(...all) - 22) / 20) * 20);
  const high = Math.ceil((Math.max(...all) + 28) / 20) * 20;
  const x = (m: number) => PAD.left + (m / end) * (width - PAD.left - PAD.right);
  const y = (v: number) => PAD.top + ((high - clamp(v, low, high)) / (high - low)) * (height - PAD.top - PAD.bottom);
  const step = high - low > 140 ? 40 : 20;
  const ticks = Array.from({ length: Math.floor(high / step) + 1 }, (_, i) => i * step).filter((t) => t >= low && t <= high);
  const time = (m: number) => {
    const day = (film.start + m) % 1440;
    return scene.clock ? `${Math.floor(day / 60)}:${String(day % 60).padStart(2, '0')}` : `Minuto ${m}`;
  };
  const marks = Array.from({ length: Math.floor(end / 60) + 1 }, (_, i) => i * 60);
  const line = (from: number, to: number) =>
    path(film.readings.filter(([m]) => m >= from && m <= to).map(([m, v]) => [x(m), y(v)]));

  const said = scene.models.map((m) => ({ ...MODELS[m], id: m, points: film.said[m][at].map((p, i) => ({ m: now + i * 5, p })).filter(({ m: t }) => t <= end) }));
  const main = said[said.length - 1];
  const alarm =
    scene.limit && values.get(now)! < scene.limit
      ? 'Ya está por debajo del límite: suena «Baja».'
      : film.rings.includes(now) ? '«Baja en camino» suena.' : '«Baja en camino» no suena.';

  const choose = (next: string) => {
    setId(next);
    setNow(scene.cases[next].now);
  };
  const point = (e: PointerEvent<SVGSVGElement>) => {
    if (e.pointerType === 'touch' && e.type === 'pointermove' && e.buttons === 0) return;
    const to = ((e.clientX - e.currentTarget.getBoundingClientRect().left - PAD.left) / (width - PAD.left - PAD.right)) * end;
    setNow(clamp(Math.round(to / 5) * 5, film.first, latest));
  };
  const rows = Array.from({ length: (model === 'g120' ? 60 : 30) / (model === 'g120' ? 10 : 5) }, (_, i) => (i + 1) * (model === 'g120' ? 10 : 5));

  return (
    <figure className="panel chart">
      <Choices label="Ejemplo" value={id} onChange={choose} options={films.map((f) => [f.id, scene.cases[f.id].name])} />
      <p className="chart-note">{scene.cases[id].note}</p>

      <div className="chart-keys">
        <Key color="var(--ink)">Lecturas</Key>
        <Key color="var(--chart-later)">Lo que pasó después</Key>
        {said.map((s) => (
          <Key key={s.id} color={s.color} dashed area={s === main}>
            {s.name}
          </Key>
        ))}
      </div>

      <div ref={ref}>
        <p className="chart-axis">Glucosa, mg/dL</p>
        <svg width={width} height={height} onPointerMove={point} onPointerDown={point} className="chart-plot" role="img" aria-label={`${scene.cases[id].name}. ${scene.cases[id].note}`}>
          <Grid ticks={ticks} y={y} width={width} />
          <path
            d={`${path(main.points.map(({ m, p }) => [x(m), y(p[2])]))}${path([...main.points].reverse().map(({ m, p }) => [x(m), y(p[1])])).replace('M', 'L')}Z`}
            fill={main.color}
            opacity="0.14"
          />
          {scene.limit && (
            <>
              <line x1={PAD.left} x2={width - PAD.right} y1={y(scene.limit)} y2={y(scene.limit)} stroke="var(--muted)" strokeWidth="1.5" strokeDasharray="6 4" />
              <text x={PAD.left + 6} y={y(scene.limit) + 15} className="chart-tick">
                Límite: {scene.limit}
              </text>
            </>
          )}
          <path d={line(now, end)} fill="none" stroke="var(--chart-later)" strokeWidth="2" strokeLinejoin="round" strokeLinecap="round" />
          <path d={line(0, now)} fill="none" stroke="var(--ink)" strokeWidth="2" strokeLinejoin="round" strokeLinecap="round" />
          <line x1={x(now)} x2={x(now)} y1={PAD.top - 6} y2={height - PAD.bottom} stroke="var(--muted)" />
          {said.map((s) => (
            <path
              key={s.id}
              d={path(s.points.filter(({ m }) => m - now <= 60).map(({ m, p }) => [x(m), y(p[0])]))}
              fill="none"
              stroke={s.color}
              strokeWidth="3"
              strokeLinecap="round"
              strokeDasharray="0.1 6"
            />
          ))}
          <circle cx={x(now)} cy={y(values.get(now)!)} r="5" fill="var(--ink)" stroke="var(--surface)" strokeWidth="2" />
          {marks.map((m) => (
            <text key={m} x={x(m)} y={height - 6} textAnchor={m === 0 ? 'start' : m === end ? 'end' : 'middle'} className="chart-tick">
              {scene.clock ? time(m) : m === 0 ? '0 min' : m}
            </text>
          ))}
        </svg>
      </div>

      <Moment value={now} min={film.first} max={latest} step={5} text={`${time(now)}: ${values.get(now)} mg/dL`} onChange={setNow} />
      <p className="chart-read tnum">
        {time(now)}: <strong>{values.get(now)} mg/dL</strong>.{' '}
        A los {scene.ahead} min,{' '}
        {said
          .filter((s) => s.points.some(({ m }) => m === now + scene.ahead))
          .map((s, i) => (
            <span key={s.id}>
              {i > 0 && ' y '}
              {s.name} estimó <strong>{number(s.points[scene.ahead / 5].p[0])}</strong>
            </span>
          ))}
        . Fueron <strong>{values.get(now + scene.ahead)}</strong>.
        {scene.limit && <strong> {alarm}</strong>}
      </p>
      <details className="chart-data">
        <summary>Ver los datos de este momento</summary>
        <div className="chart-scroll">
          <table>
            <thead>
              <tr>
                <th>Dentro de</th>
                {said.map((s) => <th key={s.id}>{s.name}</th>)}
                <th>Fueron</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((m) => (
                <tr key={m} className="tnum">
                  <td>{m} min</td>
                  {said.map((s) => {
                    const p = s.points[m / 5]?.p;
                    return <td key={s.id}>{p && m <= (s.id === 'g120' ? 60 : 30) ? `${number(p[0])} (${number(p[1])} a ${number(p[2])})` : 'No llega'}</td>;
                  })}
                  <td>{values.get(now + m)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </figure>
  );
}

// ---------- Qué cambia el resultado de NV-G30 ----------

interface Variant {
  name: string;
  /** La última media hora: minuto, 0 en este momento, y mg/dL. */
  readings: number[][];
  said: Said[];
}

const VARIANT_COLORS = ['var(--chart-red)', 'var(--chart-amber)', 'var(--chart-blue)', 'var(--chart-green)'];

const VARIANT_CASES: Record<string, { name: string; note: string }> = {
  path: { name: 'Cómo llegaste', note: 'Las tres subieron 20 en media hora y ahora están en 150. Cuenta cuándo subieron.' },
  speed: { name: 'Qué tan rápido vas', note: 'Todas están en 150. Cuanto más rápido subes, más alto llega la línea y más ancho es el margen.' },
  level: { name: 'Desde dónde bajas', note: 'Todas bajan 1,5 por minuto, con un promedio de 140. Cuanto más abajo estás, más se frena la línea.' },
  usual: { name: 'Tu promedio', note: 'Las tres llevan media hora quietas en 150. La línea se acerca un poco a tu promedio de 24 horas.' },
};

export function VariantChart() {
  const sets = data.variants as { id: string; options: Variant[] }[];
  const [id, setId] = useState('path');
  const [ref, width] = useWidth();
  const { options } = sets.find((s) => s.id === id)!;
  const height = 260;
  const all = options.flatMap((o) => [...o.readings.map((r) => r[1]), ...o.said.map((p) => p[0])]);
  const low = Math.floor((Math.min(...all) - 6) / 10) * 10;
  const high = Math.ceil((Math.max(...all) + 6) / 10) * 10;
  const step = [10, 20, 40].find((s) => (high - low) / s <= 6) ?? 50;
  const ticks = Array.from({ length: Math.floor(high / step) + 1 }, (_, i) => i * step).filter((t) => t >= low);
  const x = (m: number) => PAD.left + ((m + 30) / 60) * (width - PAD.left - PAD.right);
  const y = (v: number) => PAD.top + ((high - v) / (high - low)) * (height - PAD.top - PAD.bottom);
  const last = (o: Variant) => o.readings[o.readings.length - 1][1];
  return (
    <figure className="panel chart">
      <Choices label="Qué cambia" value={id} onChange={setId} options={sets.map((s) => [s.id, VARIANT_CASES[s.id].name])} />
      <p className="chart-note">{VARIANT_CASES[id].note}</p>
      <div className="chart-keys">
        {options.map((o, i) => (
          <Key key={o.name} color={VARIANT_COLORS[i]}>
            {o.name}
          </Key>
        ))}
      </div>
      <div ref={ref}>
        <p className="chart-axis">Glucosa, mg/dL</p>
        <svg width={width} height={height} className="chart-plot" role="img" aria-label={`${VARIANT_CASES[id].note} ${options.map((o) => `${o.name}: ${number(o.said[6][0])} en 30 minutos`).join('. ')}.`}>
          <Grid ticks={ticks} y={y} width={width} />
          <line x1={x(0)} x2={x(0)} y1={PAD.top - 6} y2={height - PAD.bottom} stroke="var(--muted)" />
          {options.map((o, i) => (
            <g key={o.name} fill="none" stroke={VARIANT_COLORS[i]} strokeLinecap="round" strokeLinejoin="round">
              <path d={path(o.readings.map(([m, v]) => [x(m), y(v)]))} strokeWidth="2" />
              <path d={path(o.said.map((p, n) => [x(n * 5), y(p[0])]))} strokeWidth="3" strokeDasharray="0.1 6" />
            </g>
          ))}
          {options.map((o) => (
            <circle key={o.name} cx={x(0)} cy={y(last(o))} r="5" fill="var(--ink)" stroke="var(--surface)" strokeWidth="2" />
          ))}
          {(width < 480 ? [-30, 0, 30] : [-30, -15, 0, 15, 30]).map((m) => (
            <text key={m} x={x(m)} y={height - 6} textAnchor={m === -30 ? 'start' : m === 30 ? 'end' : 'middle'} className="chart-tick">
              {m === 0 ? 'Ahora' : m < 0 ? `−${-m} min` : `+${m} min`}
            </text>
          ))}
        </svg>
      </div>
      <div className="chart-scroll" style={{ marginTop: '0.75rem' }}>
        <table>
          <thead>
            <tr><th>Ejemplo</th><th>En 15 min</th><th>En 30 min</th><th>Margen</th></tr>
          </thead>
          <tbody>
            {options.map((o) => (
              <tr key={o.name} className="tnum">
                <td>{o.name}</td>
                <td>{number(o.said[3][0])}</td>
                <td><strong>{number(o.said[6][0])}</strong></td>
                <td>{number(o.said[6][1])} a {number(o.said[6][2])}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </figure>
  );
}

// ---------- Cuánto pesa cada lectura ----------

const MEMORIES: [string, number, string, string | undefined][] = [
  ['NV-G30, recta lenta', 20, 'var(--chart-blue)', '5 4'],
  ['NV-G30 y NV-EL30', 9, 'var(--chart-blue)', undefined],
  ['NV-T', 4, 'var(--chart-green)', undefined],
  ['NV-T por debajo de 100', 2.5, 'var(--chart-green)', '5 4'],
];

export function WeightChart() {
  const [age, setAge] = useState(5);
  const [ref, width] = useWidth();
  const height = 190;
  const x = (m: number) => width - PAD.right - (m / 30) * (width - PAD.left - PAD.right);
  const y = (v: number) => PAD.top + (1 - v) * (height - PAD.top - PAD.bottom);
  const weight = (m: number, memory: number) => Math.exp(-m / memory);
  const point = (e: PointerEvent<SVGSVGElement>) => {
    const from = (width - PAD.right - (e.clientX - e.currentTarget.getBoundingClientRect().left)) / (width - PAD.left - PAD.right);
    setAge(clamp(Math.round(from * 30), 0, 30));
  };
  return (
    <figure className="panel chart">
      <div className="chart-keys" style={{ marginTop: 0 }}>
        {MEMORIES.map(([name, , color, dash]) => (
          <span key={name} className="inline-flex items-center gap-2">
            <svg width="22" height="10" aria-hidden="true">
              <line x1="1" x2="21" y1="5" y2="5" stroke={color} strokeWidth="2" strokeDasharray={dash} />
            </svg>
            {name}
          </span>
        ))}
      </div>
      <div ref={ref}>
        <p className="chart-axis">Peso frente a la última lectura, según hace cuánto llegó</p>
        <svg width={width} height={height} onPointerMove={point} onPointerDown={point} className="chart-plot" role="img" aria-label="Cuánto pesa una lectura según su edad. A los 9 minutos pesa el 64 % en la recta lenta de NV-G30, el 37 % en la otra y el 11 % en la flecha.">
          <Grid ticks={[0, 0.5, 1]} y={y} width={width} format={(v) => `${v * 100} %`} />
          {MEMORIES.map(([name, memory, color, dash]) => (
            <path key={name} d={path(Array.from({ length: 61 }, (_, i) => [x(i / 2), y(weight(i / 2, memory))]))} fill="none" stroke={color} strokeWidth="2" strokeDasharray={dash} />
          ))}
          <line x1={x(age)} x2={x(age)} y1={PAD.top - 6} y2={height - PAD.bottom} stroke="var(--muted)" />
          {MEMORIES.map(([name, memory, color]) => (
            <circle key={name} cx={x(age)} cy={y(weight(age, memory))} r="4.5" fill={color} stroke="var(--surface)" strokeWidth="2" />
          ))}
          {[30, 20, 10, 0].map((m) => (
            <text key={m} x={x(m)} y={height - 6} textAnchor={m === 30 ? 'start' : m === 0 ? 'end' : 'middle'} className="chart-tick">
              {m === 0 ? 'Ahora' : `${m} min`}
            </text>
          ))}
        </svg>
      </div>
      <Moment value={30 - age} min={0} max={30} step={1} text={`Hace ${age} minutos`} onChange={(v) => setAge(30 - v)} />
      <p className="chart-read tnum">
        Una lectura de hace {age} min pesa{' '}
        {MEMORIES.map(([name, memory], i) => (
          <span key={name}>
            {i > 0 && (i === MEMORIES.length - 1 ? ' y ' : ', ')}
            <strong>{number(weight(age, memory) * 100)} %</strong> en {name}
          </span>
        ))}
        .
      </p>
    </figure>
  );
}
