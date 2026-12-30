import { navigate as astroNavigate } from 'astro:transitions/client';
import { ArrowRight } from '@phosphor-icons/react/dist/csr/ArrowRight';
import { MagnifyingGlass } from '@phosphor-icons/react/dist/csr/MagnifyingGlass';
import { PlayCircle } from '@phosphor-icons/react/dist/csr/PlayCircle';
import { X } from '@phosphor-icons/react/dist/csr/X';
import { AnimatePresence, motion, useReducedMotion } from 'motion/react';
import { useEffect, useMemo, useRef, useState } from 'react';
import { NAV_ITEMS, WALKTHROUGHS } from '../data/nav';
import { withBase } from '../lib/base';

interface Result {
  title: string;
  summary: string;
  href: string;
  kind: 'Página' | 'Video';
  haystack: string;
}

/** Minúsculas y sin acentos: «configuracion» encuentra «Configuración». */
const plain = (text: string) => text.normalize('NFD').replace(/\p{M}+/gu, '').toLowerCase();

const INDEX: Result[] = [
  ...NAV_ITEMS.map((item) => ({
    title: item.title,
    summary: item.summary,
    href: item.href,
    kind: 'Página' as const,
    haystack: plain(`${item.title} ${item.summary} ${item.keywords.join(' ')}`),
  })),
  ...WALKTHROUGHS.map((v) => ({
    title: v.title,
    summary: v.summary,
    href: withBase(`/recorridos#${v.id}`),
    kind: 'Video' as const,
    haystack: plain(`${v.title} ${v.summary} ${v.badge} ${v.chapters.map((c) => `${c.label} ${c.detail}`).join(' ')}`),
  })),
];

export function SearchModal() {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const [active, setActive] = useState(0);
  const inputRef = useRef<HTMLInputElement | null>(null);
  const reduce = useReducedMotion();

  const results = useMemo(() => {
    const q = plain(query.trim());
    if (!q) return INDEX.slice(0, 7);
    const terms = q.split(/\s+/);
    return INDEX.filter((item) => terms.every((t) => item.haystack.includes(t)));
  }, [query]);

  useEffect(() => {
    setActive(0);
  }, [query, open]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setOpen((v) => !v);
      } else if (e.key === '/' && !open && document.activeElement?.tagName !== 'INPUT' && document.activeElement?.tagName !== 'TEXTAREA') {
        e.preventDefault();
        setOpen(true);
      } else if (e.key === 'Escape' && open) {
        setOpen(false);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open]);

  useEffect(() => {
    if (open) {
      setTimeout(() => inputRef.current?.focus(), 30);
    } else {
      setQuery('');
    }
  }, [open]);

  const navigate = (href: string) => {
    setOpen(false);
    void astroNavigate(href);
  };

  return (
    <>
      <button
        type="button"
        onClick={() => setOpen(true)}
        aria-label="Buscar en la documentación"
        className="flex h-10 items-center gap-2 rounded-full border px-3.5 text-sm font-semibold transition-transform active:scale-95"
        style={{
          backgroundColor: 'var(--surface)',
          borderColor: 'var(--border)',
          color: 'var(--muted)',
        }}
      >
        <MagnifyingGlass size={18} weight="bold" />
        <span className="hidden sm:inline">Buscar</span>
        <kbd
          className="whitespace-nowrap hidden rounded-md px-1.5 py-0.5 text-[11px] font-bold sm:inline"
          style={{ backgroundColor: 'var(--surface-subtle)', color: 'var(--ink)' }}
        >
          Ctrl K
        </kbd>
      </button>

      <AnimatePresence>
        {open && (
          <motion.div
            initial={reduce ? false : { opacity: 0 }}
            animate={{ opacity: 1 }}
            exit={reduce ? undefined : { opacity: 0 }}
            transition={{ duration: 0.16 }}
            onClick={() => setOpen(false)}
            className="fixed inset-0 z-50 flex items-start justify-center px-4 pt-[12vh]"
            style={{ backgroundColor: 'rgba(10, 18, 56, 0.58)', backdropFilter: 'blur(6px)' }}
          >
            <motion.div
              role="dialog"
              aria-modal="true"
              aria-label="Buscar en la documentación"
              initial={reduce ? false : { opacity: 0, scale: 0.96, y: -8 }}
              animate={{ opacity: 1, scale: 1, y: 0 }}
              exit={reduce ? undefined : { opacity: 0, scale: 0.96, y: -6 }}
              transition={{ duration: 0.2, ease: [0.23, 1, 0.32, 1] }}
              onClick={(e) => e.stopPropagation()}
              className="w-full max-w-xl overflow-hidden rounded-3xl border shadow-2xl"
              style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)' }}
            >
              <div className="flex items-center gap-3 border-b px-4 py-3.5" style={{ borderColor: 'var(--border)' }}>
                <MagnifyingGlass size={20} weight="bold" style={{ color: 'var(--accent)' }} />
                <input
                  ref={inputRef}
                  type="search"
                  value={query}
                  onChange={(e) => setQuery(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'ArrowDown') {
                      e.preventDefault();
                      setActive((i) => Math.min(results.length - 1, i + 1));
                    } else if (e.key === 'ArrowUp') {
                      e.preventDefault();
                      setActive((i) => Math.max(0, i - 1));
                    } else if (e.key === 'Enter' && results[active]) {
                      e.preventDefault();
                      navigate(results[active].href);
                    }
                  }}
                  placeholder="Busca sensores, QR, alarmas, Docker, Mesh..."
                  className="w-full bg-transparent text-base font-medium outline-none"
                  style={{ color: 'var(--ink)' }}
                />
                <button
                  type="button"
                  onClick={() => setOpen(false)}
                  aria-label="Cerrar búsqueda"
                  className="flex h-8 w-8 items-center justify-center rounded-full"
                  style={{ backgroundColor: 'var(--surface-subtle)', color: 'var(--ink)' }}
                >
                  <X size={16} weight="bold" />
                </button>
              </div>

              <div className="max-h-[55vh] overflow-y-auto p-2">
                {results.length === 0 ? (
                  <p className="px-4 py-8 text-center text-sm" style={{ color: 'var(--muted)' }}>
                    No encontramos coincidencias para «{query}». Prueba con «QR», «AiDEX», «alarma» o «Docker».
                  </p>
                ) : (
                  <ul className="flex flex-col gap-1">
                    {results.map((item, idx) => {
                      const selected = idx === active;
                      return (
                        <li key={item.href}>
                          <button
                            type="button"
                            onMouseEnter={() => setActive(idx)}
                            onClick={() => navigate(item.href)}
                            className="flex w-full items-center justify-between gap-3 rounded-2xl px-3.5 py-3 text-left transition-colors"
                            style={{
                              backgroundColor: selected ? 'var(--surface-subtle)' : 'transparent',
                            }}
                          >
                            <div className="min-w-0">
                              <div className="flex items-center gap-2">
                                {item.kind === 'Video' && (
                                  <PlayCircle size={17} weight="fill" style={{ color: 'var(--accent)' }} />
                                )}
                                <span className="font-display text-base font-bold" style={{ color: 'var(--ink)' }}>
                                  {item.title}
                                </span>
                                <span
                                  className="rounded-full px-2 py-0.5 text-[11px] font-bold"
                                  style={{ backgroundColor: 'var(--accent-soft)', color: 'var(--accent)' }}
                                >
                                  {item.kind}
                                </span>
                              </div>
                              <p className="mt-0.5 truncate text-sm" style={{ color: 'var(--muted)' }}>
                                {item.summary}
                              </p>
                            </div>
                            <ArrowRight size={16} weight="bold" style={{ color: 'var(--muted)' }} className="shrink-0" />
                          </button>
                        </li>
                      );
                    })}
                  </ul>
                )}
              </div>
            </motion.div>
          </motion.div>
        )}
      </AnimatePresence>
    </>
  );
}
