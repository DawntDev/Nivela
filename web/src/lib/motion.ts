import { useEffect, useLayoutEffect, useRef, useState, type RefObject } from 'react';

export const prefersReducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;

/** cubic-bezier(0.77, 0, 0.175, 1): la misma curva que --ease-in-out en CSS. */
function easeInOut(x: number): number {
  const axis = (t: number, a: number, b: number) => 3 * (1 - t) ** 2 * t * a + 3 * (1 - t) * t ** 2 * b + t ** 3;
  let lo = 0;
  let hi = 1;
  for (let i = 0; i < 18; i++) {
    const mid = (lo + hi) / 2;
    if (axis(mid, 0.77, 0.175) < x) lo = mid;
    else hi = mid;
  }
  return axis(lo, 0, 1);
}

export type View = readonly [from: number, to: number, yMin: number, yMax: number];

/**
 * Lleva la vista de la gráfica (tiempo y escala) de un encuadre a otro. Si se cambia a medio
 * camino, sigue desde donde va. El avance normal del reloj no se anima.
 */
export function useViewTween(target: View, ready: boolean, ms = 380): { view: View; moving: boolean } {
  const [view, setView] = useState(target);
  const [moving, setMoving] = useState(false);
  const current = useRef(target);
  const wasReady = useRef(false);
  const [from, to, yMin, yMax] = target;

  useLayoutEffect(() => {
    const start = current.current;
    const end: View = [from, to, yMin, yMax];
    const show = (v: View) => {
      current.current = v;
      setView(v);
    };
    const small =
      Math.abs(from - start[0]) + Math.abs(to - start[1]) < (to - from) * 0.02 &&
      Math.abs(yMin - start[2]) + Math.abs(yMax - start[3]) < 1;
    if (!ready || !wasReady.current || small || prefersReducedMotion()) {
      wasReady.current = ready;
      show(end);
      setMoving(false);
      return;
    }
    let frame = 0;
    const t0 = performance.now();
    setMoving(true);
    const tick = (now: number) => {
      const t = Math.min(1, Math.max(0, (now - t0) / ms));
      const k = easeInOut(t);
      show(t === 1 ? end : (start.map((v, i) => v + (end[i] - v) * k) as unknown as View));
      if (t < 1) frame = requestAnimationFrame(tick);
      else setMoving(false);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [from, to, yMin, yMax, ready, ms]);

  return { view, moving };
}

/** Lo que dura `.reveal` en CSS, con un cuadro de margen. */
const REVEAL_MS = 300;

/**
 * Conserva lo último que se mostró mientras se anima su salida. Con `open` en false el contenido
 * sigue montado hasta que termina; si vuelve a aparecer a medio camino, la transición se revierte.
 */
export function useLinger<T>(value: T | null): { shown: T | null; open: boolean } {
  const last = useRef<T | null>(null);
  const [, refresh] = useState(0);
  const open = value !== null;
  useLayoutEffect(() => {
    if (value !== null) last.current = value;
  });
  useEffect(() => {
    if (open) return;
    const id = window.setTimeout(() => {
      last.current = null;
      refresh((n) => n + 1);
    }, REVEAL_MS);
    return () => window.clearTimeout(id);
  }, [open]);
  return { shown: value ?? last.current, open };
}

/** Pasa a true la primera vez que el elemento entra en pantalla, y ahí se queda. */
export function useSeen(ref: RefObject<HTMLElement | null>): boolean {
  const [seen, setSeen] = useState(false);
  useEffect(() => {
    const el = ref.current;
    if (!el || seen) return;
    const io = new IntersectionObserver(([e]) => e.isIntersecting && setSeen(true), { threshold: 0.3 });
    io.observe(el);
    return () => io.disconnect();
  }, [ref, seen]);
  return seen;
}
