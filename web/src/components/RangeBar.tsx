import type { ClinicalStats } from '../types';

export interface Share {
  name: string;
  color: string;
  /** Porcentaje entero para mostrar; entre las cinco suman 100. */
  whole: number;
  /** Tramo de la barra que ocupa, en %. */
  start: number;
  end: number;
}

/** De muy alta a muy baja. */
export function rangeShares(stats: ClinicalStats): Share[] {
  const zones = [
    { name: 'Muy alta', pct: stats.veryHighPct, color: 'var(--very-high)' },
    { name: 'Alta', pct: stats.highPct, color: 'var(--high)' },
    { name: 'En rango', pct: stats.inRangePct, color: 'var(--in-range)' },
    { name: 'Baja', pct: stats.lowPct, color: 'var(--low)' },
    { name: 'Muy baja', pct: stats.veryLowPct, color: 'var(--very-low)' },
  ];

  // Porcentajes enteros que siempre suman 100: lo que sobra al redondear hacia abajo se
  // reparte entre las zonas con el decimal más alto
  const whole = zones.map((z) => Math.floor(z.pct));
  if (stats.count) {
    zones
      .map((z, i) => ({ i, rest: z.pct - whole[i] }))
      .sort((a, b) => b.rest - a.rest)
      .slice(0, 100 - whole.reduce((a, b) => a + b, 0))
      .forEach(({ i }) => whole[i]++);
  }

  // Cada zona ocupa de start a end, con un hueco entre vecinas. Una zona con algo de tiempo
  // siempre se ve, aunque sea menos del 1.5 %.
  const widths = zones.map((z) => (z.pct > 0 ? Math.max(1.5, z.pct) : 0));
  const total = widths.reduce((a, b) => a + b, 0) || 1;
  return zones.map(({ name, color }, i) => {
    const start = (widths.slice(i + 1).reduce((a, b) => a + b, 0) / total) * 100;
    const end = start + (widths[i] / total) * 100;
    return { name, color, whole: whole[i], start, end: widths[i] ? Math.max(start, end - (end < 99.9 ? 0.6 : 0)) : start };
  });
}

/** Barra de tiempo en rango con su lista. */
export function RangeBar({ shares, empty }: { shares: Share[]; empty: boolean }) {
  return (
    <div>
      <div className="relative h-5 overflow-hidden rounded-full" aria-hidden="true">
        {shares.map((z) => (
          <div
            key={z.name}
            className="share-clip absolute inset-0"
            style={{ backgroundColor: z.color, clipPath: `inset(0 ${100 - z.end}% 0 ${z.start}%)` }}
          />
        ))}
      </div>
      <ul className="mt-5 flex flex-col gap-x-6 gap-y-2 text-base sm:flex-row sm:flex-wrap">
        {[...shares].reverse().map((z) => (
          <li key={z.name} className="flex items-center gap-2">
            <span className="h-3 w-3 rounded-full" style={{ backgroundColor: z.color }} />
            {z.name}{' '}
            <strong className="tnum ml-auto whitespace-nowrap font-semibold sm:ml-0">{empty ? '--' : `${z.whole} %`}</strong>
          </li>
        ))}
      </ul>
    </div>
  );
}
