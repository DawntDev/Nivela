import { useLayoutEffect, useRef, useState } from 'react';
import { formatGlucose } from '../lib/glucose';
import { prefersReducedMotion } from '../lib/motion';
import type { GlucoseUnit } from '../types';

/** Curva logarítmica: cubre casi todo el recorrido al principio y frena al llegar. */
const logarithmic = (t: number) => Math.log1p(30 * t) / Math.log1p(30);

/**
 * Lectura que cuenta: desde 0 al abrir y desde la anterior cuando llega una nueva.
 * El lector de pantalla recibe siempre la lectura final, nunca el conteo.
 */
export function Count({ mgdl, unit }: { mgdl: number; unit: GlucoseUnit }) {
  const [shown, setShown] = useState(0);
  const current = useRef(0);

  useLayoutEffect(() => {
    const start = current.current;
    const show = (v: number) => {
      current.current = v;
      setShown(v);
    };
    if (!Number.isFinite(mgdl) || document.hidden || prefersReducedMotion()) {
      show(mgdl);
      return;
    }
    if (start === mgdl) return;
    const ms = Math.min(800, Math.max(300, Math.abs(mgdl - start) * 12));
    let frame = 0;
    let t0 = 0;
    const tick = (now: number) => {
      t0 ||= now;
      const t = Math.min(1, (now - t0) / ms);
      show(t === 1 ? mgdl : start + (mgdl - start) * logarithmic(t));
      if (t < 1) frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
    // Si la pestaña se oculta o se imprime a medio conteo, queda la lectura real
    const finish = () => {
      cancelAnimationFrame(frame);
      show(mgdl);
    };
    document.addEventListener('visibilitychange', finish);
    window.addEventListener('beforeprint', finish);
    return () => {
      cancelAnimationFrame(frame);
      document.removeEventListener('visibilitychange', finish);
      window.removeEventListener('beforeprint', finish);
    };
  }, [mgdl]);

  const final = formatGlucose(mgdl, unit);
  const text = formatGlucose(shown, unit);
  return (
    <>
      <span className="sr-only">{final}</span>
      {/* La cifra más larga reserva el ancho, para que la flecha no se mueva al contar */}
      <span aria-hidden="true" className="inline-grid">
        <span className="invisible [grid-area:1/1]">{text.length > final.length ? text : final}</span>
        <span className="[grid-area:1/1]">{text}</span>
      </span>
    </>
  );
}
