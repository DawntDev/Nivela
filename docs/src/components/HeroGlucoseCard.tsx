import { motion, useReducedMotion } from 'motion/react';
import { useState } from 'react';

const RANGES = [
  {
    hours: '3 h',
    reading: 118,
    delta: '+2 mg/dL',
    forecast: '122 mg/dL',
    tir: '91 %',
    curve: 'M 8 88 C 52 80, 96 62, 146 68 C 194 74, 232 62, 272 56',
    ahead: 'M 272 56 C 296 53, 318 50, 342 48',
    band: 'M 272 56 C 296 47, 318 39, 342 32 L 342 64 C 318 61, 296 59, 272 56 Z',
    dot: { x: 272, y: 56 },
  },
  {
    hours: '6 h',
    reading: 118,
    delta: '+2 mg/dL',
    forecast: '122 mg/dL',
    tir: '88 %',
    curve: 'M 8 64 C 54 34, 102 28, 146 58 C 190 86, 228 66, 272 56',
    ahead: 'M 272 56 C 296 53, 318 50, 342 48',
    band: 'M 272 56 C 296 47, 318 39, 342 32 L 342 64 C 318 61, 296 59, 272 56 Z',
    dot: { x: 272, y: 56 },
  },
  {
    hours: '12 h',
    reading: 118,
    delta: '+2 mg/dL',
    forecast: '122 mg/dL',
    tir: '84 %',
    curve: 'M 8 78 C 44 96, 88 26, 134 38 C 180 50, 222 76, 272 56',
    ahead: 'M 272 56 C 296 53, 318 50, 342 48',
    band: 'M 272 56 C 296 47, 318 39, 342 32 L 342 64 C 318 61, 296 59, 272 56 Z',
    dot: { x: 272, y: 56 },
  },
] as const;

export function HeroGlucoseCard() {
  const [selected, setSelected] = useState(1);
  const reduce = useReducedMotion();
  const data = RANGES[selected];

  return (
    <motion.div
      initial={reduce ? false : { opacity: 0, y: 18, scale: 0.98 }}
      animate={{ opacity: 1, y: 0, scale: 1 }}
      transition={{ duration: 0.55, ease: [0.23, 1, 0.32, 1] }}
      className="relative overflow-hidden rounded-[32px] p-6 text-white shadow-2xl sm:p-7"
      style={{
        backgroundColor: '#1f3bff',
        boxShadow: '0 24px 60px rgba(31, 59, 255, 0.28)',
      }}
    >
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-2 text-sm font-semibold text-[#d6e0ff]">
          <span className="live-dot shrink-0" aria-hidden="true" />
          <span>En vivo · ejemplo interactivo</span>
        </div>

        <div
          role="group"
          aria-label="Cambiar rango de la gráfica de ejemplo"
          className="relative flex shrink-0 rounded-full p-1"
          style={{ backgroundColor: 'rgba(255,255,255,0.16)' }}
        >
          {RANGES.map((r, i) => (
            <button
              key={r.hours}
              type="button"
              onClick={() => setSelected(i)}
              className="relative z-10 whitespace-nowrap rounded-full px-3 py-1 text-xs font-bold transition-colors"
              style={{ color: selected === i ? '#0c1452' : '#ffffff' }}
            >
              {selected === i && (
                <motion.span
                  layoutId="hero-range-pill"
                  transition={reduce ? { duration: 0 } : { type: 'spring', duration: 0.38, bounce: 0.15 }}
                  className="absolute inset-0 -z-10 rounded-full bg-white"
                />
              )}
              {r.hours}
            </button>
          ))}
        </div>
      </div>

      <div className="mt-5 flex flex-wrap items-end justify-between gap-4">
        <div className="flex items-end gap-3">
          <span className="font-display tnum text-7xl font-bold leading-[0.82] tracking-[-0.045em] sm:text-8xl">
            {data.reading}
          </span>
          <div className="pb-1">
            <div className="text-base font-bold">En rango</div>
            <div className="text-sm text-[#d6e0ff]">{data.delta} · mg/dL</div>
          </div>
        </div>
        <div className="rounded-2xl px-3.5 py-2 text-right" style={{ backgroundColor: 'rgba(255,255,255,0.14)' }}>
          <div className="text-xs font-semibold text-[#d6e0ff]">En rango ({data.hours})</div>
          <div className="font-display tnum text-2xl font-bold">{data.tir}</div>
        </div>
      </div>

      <svg viewBox="0 0 356 124" className="mt-5 h-32 w-full overflow-visible" aria-hidden="true">
        <rect x="0" y="24" width="356" height="68" rx="8" fill="#ffffff" fillOpacity="0.08" />
        <line x1="0" y1="24" x2="356" y2="24" stroke="#ffffff" strokeOpacity="0.48" strokeDasharray="2 6" />
        <line x1="0" y1="92" x2="356" y2="92" stroke="#ffffff" strokeOpacity="0.48" strokeDasharray="2 6" />
        <motion.path
          d={data.band}
          fill="#ffffff"
          fillOpacity="0.16"
          initial={false}
          animate={{ d: data.band }}
          transition={{ duration: 0.42, ease: [0.77, 0, 0.175, 1] }}
        />
        <motion.path
          d={data.ahead}
          fill="none"
          stroke="#ffffff"
          strokeWidth="4"
          strokeLinecap="round"
          strokeDasharray="0.5 8"
          initial={false}
          animate={{ d: data.ahead }}
          transition={{ duration: 0.42, ease: [0.77, 0, 0.175, 1] }}
        />
        <motion.path
          d={data.curve}
          fill="none"
          stroke="#ffffff"
          strokeWidth="6"
          strokeLinecap="round"
          initial={false}
          animate={{ d: data.curve }}
          transition={{ duration: 0.42, ease: [0.77, 0, 0.175, 1] }}
        />
        <g transform={`translate(${data.dot.x} ${data.dot.y})`}>
          <circle className="reading-ping" cx="0" cy="0" r="9" fill="#ffffff" />
          <circle cx="0" cy="0" r="9" fill="#ffffff" />
        </g>
      </svg>

      <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-xs font-medium text-[#d6e0ff]">
        <span>Punteado: cerca de {data.forecast} en 30 min, estimado</span>
        <span>Prueba cambiar el rango arriba ↑</span>
      </div>
    </motion.div>
  );
}
