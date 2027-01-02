/**
 * Las alarmas de la app, para probarlas en la documentación con los límites que elija quien lee. Repite lo que hacen
 * `core/glucose/src/pace.rs` y `core/glucose/src/alarms.rs`: si cambian allí, cambia también aquí.
 * Todo va en minutos y mg/dL.
 */

export type Kind = 'Urgent' | 'Low' | 'Forecast' | 'Falling' | 'High' | 'Elevated' | 'Rising' | 'Lost';

/** Minuto, mg/dL, cambio por minuto en 5 minutos, NV-T, y lo más bajo y lo más alto que NV-EL30 espera en media hora. */
export type Row = [number, number, number | null, number | null, number, number];

export interface Settings {
  urgent: boolean;
  low: boolean;
  elevated: boolean;
  high: boolean;
  forecast: boolean;
  rate: boolean;
  lost: boolean;
  limits: Record<LimitKind, number>;
  /** Cada cuántos minutos se repite «Alta». */
  every: number;
}
export type LimitKind = 'Urgent' | 'Low' | 'Elevated' | 'High';

/** Como viene la app recién instalada. */
export const DEFAULTS: Settings = {
  urgent: true, low: true, elevated: false, high: true, forecast: false, rate: false, lost: true,
  limits: { Urgent: 54, Low: 70, Elevated: 180, High: 250 }, every: 60,
};

const GAP = 5;
/** Entre qué valores se mueve cada límite sin que dos se crucen. */
export function limitRange(kind: LimitKind, l: Settings['limits']): [number, number] {
  if (kind === 'Urgent') return [40, Math.min(65, l.Low - GAP)];
  if (kind === 'Low') return [Math.max(60, l.Urgent + GAP), 100];
  if (kind === 'Elevated') return [140, Math.min(300, l.High - GAP)];
  return [Math.max(180, l.Elevated + GAP), 400];
}

// ---------- El ritmo: core/glucose/src/pace.rs ----------

export interface Side {
  coming: boolean;
  turned: boolean;
  /** Cada cuánto repetir mientras se aleja del rango. */
  wait: number | null;
}
interface Pace { down: Side; up: Side }

const clamp = (v: number, low: number, high: number) => Math.min(high, Math.max(low, v));

class Track {
  way: number;
  agree = 0;
  going = false;
  turned = false;
  fast = false;
  moving = false;
  arrow = 0;
  constructor(way: 1 | -1) {
    this.way = way;
  }

  step(now: number, rawRate: number, rawArrow: number, ahead: number, limit: number) {
    const rate = rawRate * this.way;
    const arrow = rawArrow * this.way;
    const past = (v: number) => (v - limit) * this.way > 0;
    if (arrow <= -0.5) this.turned = true;
    if (arrow >= 0 || rate >= 1) this.turned = false;
    this.fast = !this.turned && rate >= 1 && past(ahead) && (past(now) || Math.abs(ahead - now) >= 5);
    this.agree = this.fast ? this.agree + 1 : 0;
    if (this.fast || (past(now) && arrow >= 0.5)) this.going = true;
    if (this.turned || (arrow < 0.4 && !this.fast)) this.going = false;
    this.moving = this.fast || (this.going && past(now) && past(ahead));
    this.arrow = arrow;
  }
}

export function pace(rows: Row[], i: number, limits: Settings['limits']): Pace | null {
  if (rows[i][3] === null) return null;
  let down = new Track(-1);
  let up = new Track(1);
  let first = i;
  while (first > 0 && rows[i][0] - rows[first - 1][0] <= 45) first--;
  for (let k = first; k <= i; k++) {
    const [t, now, rate, arrow, lowest, highest] = rows[k];
    if (k > 0 && t - rows[k - 1][0] > 16) [down, up] = [new Track(-1), new Track(1)];
    if (arrow === null) continue;
    down.step(now, rate ?? arrow, arrow, lowest, limits.Low);
    up.step(now, rate ?? arrow, arrow, highest, limits.High);
  }
  const now = rows[i][1];
  const speed = Math.max(down.arrow, down.fast ? 1 : 0.5);
  const slowly = 3 * (1 + 6 * (1 - clamp(speed, 0.5, 1)));
  const above = now > limits.High;
  return {
    down: {
      coming: down.agree >= 2,
      turned: down.turned,
      // Un tercio de lo que falta para llegar a la muy baja
      wait: down.moving ? clamp(Math.max((now - limits.Urgent) / speed / 3, slowly), 3, 15) : null,
    },
    up: { coming: false, turned: up.turned, wait: above && up.moving ? 60 : null },
  };
}

// ---------- Cuándo suena: core/glucose/src/alarms.rs ----------

const MARGIN = 5;
const STALE = 15;
const SNOOZE = 15;
const MAX_RING = 10;
const SHORT_RING = 1;
const STEADY: Partial<Record<Kind, number>> = { Urgent: 30, High: 120 };
const FURTHER_DROP: Partial<Record<Kind, number>> = { Urgent: 5, Low: 10 };
const LESSER: Partial<Record<Kind, Kind[]>> = {
  Urgent: ['Low', 'Forecast', 'Falling'], Low: ['Forecast', 'Falling'], Forecast: ['Falling'], High: ['Rising'], Elevated: ['Rising'],
};

const allows = (on: Settings, kind: Kind) =>
  ({ Urgent: on.urgent, Low: on.low, High: on.high, Elevated: on.elevated, Lost: on.lost, Falling: on.rate, Rising: on.rate, Forecast: on.forecast })[kind];

const sideOf = (pace: Pace | null, kind: Kind): Side | null =>
  !pace ? null : kind === 'Urgent' || kind === 'Low' || kind === 'Forecast' ? pace.down : kind === 'High' ? pace.up : null;

/** Una vez que sonó: de cuándo a cuándo y con qué lectura. `silenced` si la cortó quien la atendió. */
export interface Ring {
  kind: Kind;
  from: number;
  to: number;
  mgdl: number;
  again: boolean;
  silenced: boolean;
}

/** Lo que se ve en la pantalla en un minuto. */
export interface Moment {
  ringing: Kind | null;
  /** Sonó, nadie la silenció y lo que la causó sigue ahí. */
  pending: Kind | null;
  /** La última silenciada, hasta cuándo. */
  silenced: { kind: Kind; until: number } | null;
  /** Ya va de vuelta al rango. */
  turned: boolean;
  /** En cuántos minutos se repite si sigue así. */
  next: number | null;
}

export interface Night {
  rings: Ring[];
  /** De cuándo a cuándo estuvo silenciada. */
  pauses: { kind: Kind; from: number; to: number }[];
  moments: Moment[];
}

interface Snooze { until: number; mgdl: number; rang: number }

/** Lo que habría sonado con esas lecturas si alguien tocara «Silenciar» en esos minutos. */
export function simulate(rows: Row[], on: Settings, silences: number[]): Night {
  const night: Night = { rings: [], pauses: [], moments: [] };
  const end = rows[rows.length - 1][0];
  const limits = on.limits;
  const snoozes = new Map<Kind, Snooze>();
  let open: { kind: Kind; mgdl: number; ended: boolean } | null = null;
  let ring: (Ring & { short: boolean }) | null = null;
  let last = -1;
  let now: Pace | null = null;
  let m = 0;

  const remember = (kind: Kind, mgdl: number, until: number, rang = until) => {
    for (const each of [kind, ...(LESSER[kind] ?? [])]) snoozes.set(each, { until, mgdl, rang });
  };
  const rest = (kind: Kind) => {
    const side = sideOf(now, kind);
    return !side ? 5 : side.turned ? null : (side.wait ?? STEADY[kind] ?? null);
  };
  const stop = (silenced = false) => {
    if (!ring) return;
    ring.to = m;
    ring.silenced = silenced;
    ring = null;
  };

  const conditions = (): Kind[] => {
    const [t, mgdl, rawRate, , lowest] = rows[last];
    if (m - t > STALE) return on.lost && m - t <= 360 ? ['Lost'] : [];
    const held = open && !open.ended ? open.kind : null;
    const below = (kind: LimitKind) => mgdl < limits[kind] + (held === kind ? MARGIN : 0);
    const above = (kind: LimitKind) => mgdl > limits[kind] - (held === kind ? MARGIN : 0);
    if (on.urgent && below('Urgent')) return ['Urgent'];
    if (on.low && below('Low')) return ['Low'];
    const rate = rawRate ?? 0;
    const found: Kind[] = [];
    if (on.forecast && mgdl >= limits.Low && (now?.down.coming || (held === 'Forecast' && lowest < limits.Low))) found.push('Forecast');
    if (on.rate && rate <= -3) found.push('Falling');
    if (on.high && above('High')) found.push('High');
    if (on.elevated && above('Elevated') && (held === 'Elevated' || rate > -1)) found.push('Elevated');
    if (on.rate && rate >= 3) found.push('Rising');
    return found;
  };

  const due = (kind: Kind, mgdl: number) => {
    const before = snoozes.get(kind);
    const side = sideOf(now, kind);
    const turned = !!side?.turned && (kind !== 'Urgent' || !!before);
    if (kind === ring?.kind) return !turned || kind === 'Urgent';
    if (turned) return false;
    if (!before) return true;
    const drop = FURTHER_DROP[kind];
    if (drop && mgdl <= before.mgdl - drop) return true;
    if (m < before.until) return false;
    if (!side || (kind === 'High' && mgdl >= before.mgdl + 50)) return true;
    const wait = rest(kind);
    return wait !== null && m - before.rang >= wait - 1 / 3;
  };

  const evaluate = () => {
    const mgdl = rows[last][1];
    now = m - rows[last][0] <= 10 ? pace(rows, last, limits) : null;
    if (mgdl <= limits.Elevated - MARGIN) snoozes.delete('Elevated');
    for (const kind of ['Urgent', 'Low', 'High'] as const) {
      const before = snoozes.get(kind);
      const recovered = kind === 'High' ? mgdl <= limits.High - MARGIN : mgdl >= limits[kind] + MARGIN;
      if (before && before.until <= m && recovered) snoozes.delete(kind);
    }
    const all = conditions();
    const kind = all.find((k) => due(k, mgdl));
    if (!kind) {
      if (ring && (ring.kind === 'Falling' || ring.kind === 'Rising')) remember(ring.kind, open!.mgdl, m + SNOOZE);
      else if (ring && (ring.kind === 'Forecast' || (all.length && sideOf(now, ring.kind)))) remember(ring.kind, open!.mgdl, m, ring.from);
      stop();
      if (open && !all.length) open.ended = true;
      return;
    }
    if (ring?.kind === kind) {
      open!.mgdl = mgdl;
      return;
    }
    stop();
    const again = snoozes.has(kind);
    ring = { kind, from: m, to: m, mgdl, again, silenced: false, short: !!sideOf(now, kind) && kind !== 'Urgent' && (kind === 'Forecast' || again) };
    night.rings.push(ring);
    open = { kind, mgdl, ended: false };
    if (kind === 'High') snoozes.set('Elevated', { until: m + on.every, mgdl, rang: m + on.every });
  };

  /** Sonó todo su tiempo y nadie respondió. */
  const unanswered = () => {
    const { kind, from, short } = ring!;
    const paced = !!sideOf(now, kind);
    const since = paced && short ? from : m;
    const wait = kind === 'Elevated' ? on.every - MAX_RING : rest(kind);
    remember(kind, open!.mgdl, paced || wait === null ? m : since + wait, since);
    stop();
  };

  const silence = () => {
    if (!open || open.ended || !allows(on, open.kind)) return;
    const until = m + (open.kind === 'Elevated' ? on.every : SNOOZE);
    remember(open.kind, open.mgdl, until, m);
    night.pauses.push({ kind: open.kind, from: m, to: until });
    stop(true);
    open = null;
  };

  for (; m <= end; m++) {
    const current = ring as (Ring & { short: boolean }) | null;
    if (current && m - current.from >= (current.short ? SHORT_RING : MAX_RING)) unanswered();
    const reading = rows[last + 1]?.[0] === m;
    if (reading) last++;
    if (last >= 0 && (reading || m - rows[last][0] > STALE)) evaluate();
    if (silences.includes(m)) silence();

    const sounding = ring as Ring | null;
    const waiting = open as { kind: Kind; ended: boolean } | null;
    const pause = night.pauses[night.pauses.length - 1];
    const subject = waiting && !waiting.ended ? waiting.kind : pause?.kind;
    const before = subject && snoozes.get(subject);
    const wait = subject ? rest(subject) : null;
    night.moments.push({
      ringing: sounding?.kind ?? null,
      pending: waiting && !waiting.ended ? waiting.kind : null,
      silenced: pause && m < pause.to ? { kind: pause.kind, until: pause.to } : null,
      turned: !!subject && !!sideOf(now, subject)?.turned,
      next: !sounding && before && wait !== null ? Math.max(0, Math.ceil(Math.max(before.until, before.rang + wait) - m)) : null,
    });
  }
  const sounding = ring as Ring | null;
  if (sounding) sounding.to = end;
  return night;
}
