import { useCallback, useEffect, useRef, useState } from 'react';

const HASH = '#reporte';

/** El reporte vive en la dirección: «atrás» vuelve al panel y se puede guardar como favorito. */
export function useReportRoute() {
  const [open, setOpen] = useState(() => window.location.hash === HASH);
  const scroll = useRef(0);
  const pushed = useRef(false);

  useEffect(() => {
    const sync = () => {
      const next = window.location.hash === HASH;
      if (!next) pushed.current = false;
      setOpen(next);
    };
    window.addEventListener('popstate', sync);
    window.addEventListener('hashchange', sync);
    return () => {
      window.removeEventListener('popstate', sync);
      window.removeEventListener('hashchange', sync);
    };
  }, []);

  useEffect(() => {
    // Sin return: scrollTo devuelve una promesa en Chrome, y React la tomaría por la limpieza del efecto
    window.scrollTo(0, open ? 0 : scroll.current);
  }, [open]);

  const show = useCallback(() => {
    scroll.current = window.scrollY;
    pushed.current = true;
    window.history.pushState(null, '', HASH);
    setOpen(true);
  }, []);
  const hide = useCallback(() => {
    if (pushed.current) return window.history.back();
    window.history.replaceState(null, '', window.location.pathname + window.location.search);
    setOpen(false);
  }, []);
  return { open, show, hide };
}
