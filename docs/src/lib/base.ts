/**
 * Prefijo de ruta configurado en Astro (`/` en local, `/nivela` en GitHub Pages).
 */
export const BASE = import.meta.env.BASE_URL.replace(/\/+$/, '');

export function withBase(path: string): string {
  if (!path.startsWith('/')) return path;
  if (BASE && (path === BASE || path.startsWith(`${BASE}/`))) return path;
  if (path === '/') return BASE ? `${BASE}/` : '/';
  return `${BASE}${path}`;
}
