import { useLayoutEffect, useRef, useState } from 'react';

/**
 * Ancho real del contenedor, para dibujar los SVG a escala 1:1 y que el texto no encoja
 * en móvil, y factor de letra del sistema (1 = 16 px) para que los rótulos
 * crezcan con ella, hasta 1.5 para que sigan cabiendo en un teléfono.
 */
export function useWidth<T extends HTMLElement>(initial = 800) {
  const ref = useRef<T | null>(null);
  const [width, setWidth] = useState(initial);
  const [scale, setScale] = useState(1);
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el) return;
    const update = () => {
      setWidth(Math.max(160, Math.round(el.clientWidth)));
      const rem = parseFloat(getComputedStyle(document.documentElement).fontSize) / 16;
      setScale(Math.min(1.5, Math.max(1, rem || 1)));
    };
    update();
    const ro = new ResizeObserver(update);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);
  return [ref, width, scale] as const;
}
