import type { AgpBucket, GlucoseUnit } from '../types';
import { formatGlucose } from '../lib/glucose';

interface AgpChartProps {
  buckets: AgpBucket[];
  unit: GlucoseUnit;
  lowLimit: number;
  highLimit: number;
}

const W = 540;
const H = 215;
const PAD = { top: 14, right: 16, bottom: 28, left: 42 };

export function AgpChart({ buckets, unit, lowLimit, highLimit }: AgpChartProps) {
  const populated = buckets.filter((b) => b.count > 0);
  if (populated.length < 3) {
    return (
      <div
        className="flex h-[200px] items-center justify-center rounded-xl border border-dashed text-xs"
        style={{ borderColor: 'var(--border)', color: 'var(--muted)' }}
      >
        Se necesitan más horas de lecturas para construir el perfil AGP de 24 h.
      </div>
    );
  }

  const innerW = W - PAD.left - PAD.right;
  const innerH = H - PAD.top - PAD.bottom;

  const yMin = 50;
  const maxVal = Math.max(highLimit + 40, ...populated.map((b) => b.p90 + 15));
  const yMax = Math.min(350, Math.max(220, maxVal));

  const xOf = (hour: number) => PAD.left + (hour / 23) * innerW;
  const yOf = (mgdl: number) =>
    PAD.top + (1 - (mgdl - yMin) / Math.max(1, yMax - yMin)) * innerH;

  const makeArea = (upperKey: 'p90' | 'p75', lowerKey: 'p10' | 'p25') => {
    const topPts = populated.map((b) => `${xOf(b.hour).toFixed(1)},${yOf(b[upperKey]).toFixed(1)}`);
    const botPts = [...populated]
      .reverse()
      .map((b) => `${xOf(b.hour).toFixed(1)},${yOf(b[lowerKey]).toFixed(1)}`);
    return `M ${topPts.join(' L ')} L ${botPts.join(' L ')} Z`;
  };

  const medianLine = populated
    .map((b, i) => `${i === 0 ? 'M' : 'L'} ${xOf(b.hour).toFixed(1)},${yOf(b.p50).toFixed(1)}`)
    .join(' ');

  const yTicks = [70, 140, 180, 240].filter((v) => v <= yMax);
  const xHours = [0, 6, 12, 18, 23];

  return (
    <svg viewBox={`0 0 ${W} ${H}`} className="w-full h-auto" role="img" aria-label="Perfil ambulatorio AGP 24 horas">
      {/* Target corridor */}
      <rect
        x={PAD.left}
        y={yOf(highLimit)}
        width={innerW}
        height={Math.max(0, yOf(lowLimit) - yOf(highLimit))}
        fill="var(--band-fill)"
      />

      {yTicks.map((v) => (
        <g key={v}>
          <line
            x1={PAD.left}
            x2={W - PAD.right}
            y1={yOf(v)}
            y2={yOf(v)}
            stroke="var(--grid-line)"
            strokeDasharray={v === lowLimit || v === highLimit ? '4 4' : undefined}
          />
          <text
            x={PAD.left - 8}
            y={yOf(v) + 3.5}
            textAnchor="end"
            className="font-mono-num"
            fill="var(--muted)"
            fontSize="10"
          >
            {formatGlucose(v, unit)}
          </text>
        </g>
      ))}

      {xHours.map((h) => (
        <text
          key={h}
          x={xOf(h)}
          y={H - 8}
          textAnchor={h === 0 ? 'start' : h === 23 ? 'end' : 'middle'}
          className="font-mono-num"
          fill="var(--muted)"
          fontSize="10"
        >
          {`${String(h).padStart(2, '0')}:00`}
        </text>
      ))}

      {/* P10 - P90 outer band */}
      <path d={makeArea('p90', 'p10')} fill="var(--accent)" fillOpacity={0.13} />

      {/* P25 - P75 interquartile band */}
      <path d={makeArea('p75', 'p25')} fill="var(--accent)" fillOpacity={0.26} />

      {/* P50 median curve */}
      <path
        d={medianLine}
        fill="none"
        stroke="var(--accent)"
        strokeWidth={2.4}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}
