import { useEffect, useState } from 'react';

/** Mantiene la pantalla encendida mientras el componente está puesto. Dice si lo está consiguiendo. */
export function useWakeLock(): boolean {
  const [held, setHeld] = useState(true); // optimista: no avisar antes de saberlo
  useEffect(() => {
    let alive = true;
    let lock: WakeLockSentinel | null = null;
    const request = async () => {
      if (document.visibilityState !== 'visible' || (lock && !lock.released)) return;
      try {
        // Falta en páginas sin https, y se niega con la batería muy baja
        const next = await navigator.wakeLock.request('screen');
        if (!alive) return void next.release();
        lock = next;
        next.addEventListener('release', () => alive && setHeld(false));
        setHeld(true);
      } catch {
        if (alive) setHeld(false);
      }
    };
    void request();
    // El navegador lo suelta al cambiar de pestaña, y puede hacerlo por su cuenta
    document.addEventListener('visibilitychange', request);
    const retry = window.setInterval(request, 60_000);
    return () => {
      alive = false;
      document.removeEventListener('visibilitychange', request);
      window.clearInterval(retry);
      void lock?.release();
    };
  }, []);
  return held;
}
