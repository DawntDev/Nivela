import { useEffect, useRef, useState } from 'react';
import { prefersReducedMotion } from '../lib/motion';

/**
 * Bienvenida animada en la primera carga: dibuja la «n» de Nivela trazo a trazo
 * con la misma geometría exacta, paleta Pico y coreografía que la app Android.
 */
export function SplashScreen({ onDone }: { onDone: () => void }) {
  const [exiting, setExiting] = useState(false);
  const archRef = useRef<SVGPathElement | null>(null);
  const glowRef = useRef<SVGCircleElement | null>(null);
  const doneRef = useRef(onDone);
  doneRef.current = onDone;

  useEffect(() => {
    if (prefersReducedMotion()) {
      const t = window.setTimeout(() => doneRef.current(), 220);
      return () => window.clearTimeout(t);
    }

    let raf = 0;
    const archStart = performance.now() + 160;
    const archDuration = 680;
    const easeOut = (t: number) => 1 - Math.pow(1 - t, 3);

    const tick = (now: number) => {
      const path = archRef.current;
      const glow = glowRef.current;
      if (path && glow) {
        const raw = (now - archStart) / archDuration;
        if (raw <= 0) {
          glow.style.opacity = '0';
        } else {
          const p = easeOut(Math.min(1, raw));
          const pt = path.getPointAtLength(path.getTotalLength() * p);
          glow.setAttribute('cx', pt.x.toFixed(1));
          glow.setAttribute('cy', pt.y.toFixed(1));
          glow.style.opacity = raw < 1 ? '0.75' : String(Math.max(0, 1 - (raw - 1) * 3) * 0.65);
        }
      }
      if (now < archStart + archDuration + 320) {
        raf = window.requestAnimationFrame(tick);
      }
    };
    raf = window.requestAnimationFrame(tick);

    const exitTimer = window.setTimeout(() => setExiting(true), 980);
    const finishTimer = window.setTimeout(() => doneRef.current(), 1260);
    return () => {
      window.cancelAnimationFrame(raf);
      window.clearTimeout(exitTimer);
      window.clearTimeout(finishTimer);
    };
  }, []);

  return (
    <div
      className={`nivela-splash no-print${exiting ? ' nivela-splash-out' : ''}`}
      onClick={() => onDone()}
      role="status"
      aria-label="Cargando Nivela"
    >
      <div className="flex flex-col items-center">
        <svg viewBox="0 0 256 256" className="h-32 w-32 overflow-visible sm:h-36 sm:w-36" aria-hidden="true">
          <defs>
            <radialGradient id="nivela-splash-glow">
              <stop offset="0%" stopColor="var(--splash-glow)" stopOpacity="0.9" />
              <stop offset="100%" stopColor="var(--splash-glow)" stopOpacity="0" />
            </radialGradient>
          </defs>

          {/* Guías sutiles de rango objetivo */}
          <g className="nivela-splash-guides" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round">
            <line x1="14" y1="80" x2="242" y2="80" />
            <line x1="14" y1="176" x2="242" y2="176" />
          </g>

          {/* Trazo 1: asta izquierda */}
          <path
            className="nivela-splash-stem"
            d="M47 57 L47 199"
            pathLength={100}
            fill="none"
            stroke="currentColor"
            strokeWidth="46"
            strokeLinecap="round"
            strokeLinejoin="round"
          />

          {/* Trazo 2: arco «Pico» */}
          <path
            ref={archRef}
            className="nivela-splash-arch"
            d="M47 129 C47 82 70 57 101 57 C134 57 153 82 155 124 C157 168 171 199 209 199"
            pathLength={100}
            fill="none"
            stroke="currentColor"
            strokeWidth="46"
            strokeLinecap="round"
            strokeLinejoin="round"
          />

          {/* Halo vivo siguiendo la punta del trazo */}
          <circle ref={glowRef} cx="47" cy="129" r="34" fill="url(#nivela-splash-glow)" style={{ opacity: 0 }} />

          {/* Onda suave al aterrizar en (209, 199) */}
          <circle
            className="nivela-splash-ripple"
            cx="209"
            cy="199"
            r="23"
            fill="none"
            stroke="var(--splash-glow)"
            strokeWidth="3.5"
          />
        </svg>

        <span className="nivela-splash-word mt-4 font-display text-[2rem] font-bold tracking-[-0.03em]">nivela</span>
      </div>
    </div>
  );
}
