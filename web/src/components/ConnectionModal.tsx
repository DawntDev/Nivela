import { useEffect, useRef, useState, type FormEvent } from 'react';
import { X } from 'lucide-react';
import type { ConnectionConfig, GlucoseUnit } from '../types';

interface ConnectionModalProps {
  config: ConnectionConfig;
  unit: GlucoseUnit;
  onClose: () => void;
  onSave: (next: ConnectionConfig) => void;
}

const SOURCES: { mode: ConnectionConfig['mode']; name: string; hint: string }[] = [
  { mode: 'nivela', name: 'Servidor Nivela', hint: 'Tiempo real e historial guardado.' },
  { mode: 'juggluco', name: 'Juggluco en el teléfono', hint: 'Directo, dentro de tu red.' },
  { mode: 'demo', name: 'Demostración', hint: 'Datos inventados para probar.' },
];

export function ConnectionModal({ config, unit, onClose, onSave }: ConnectionModalProps) {
  const ref = useRef<HTMLDialogElement | null>(null);
  const [draft, setDraft] = useState<ConnectionConfig>(config);
  const [low, setLow] = useState(String(config.lowLimitMgdl));
  const [high, setHigh] = useState(String(config.highLimitMgdl));
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    if (!el.open) {
      // El foco entra en la opción elegida, no en el botón de cerrar
      el.querySelector('input:checked')?.setAttribute('autofocus', '');
      el.showModal();
    }
    if ('closedBy' in HTMLDialogElement.prototype) return;
    // Safari aún no cierra al tocar fuera (closedby)
    const outside = (e: PointerEvent) => {
      const r = el.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    let pressed = false;
    const down = (e: PointerEvent) => {
      pressed = outside(e);
    };
    const up = (e: PointerEvent) => {
      if (pressed && outside(e)) el.close();
    };
    el.addEventListener('pointerdown', down);
    el.addEventListener('pointerup', up);
    return () => {
      el.removeEventListener('pointerdown', down);
      el.removeEventListener('pointerup', up);
    };
  }, []);

  const pickMode = (mode: ConnectionConfig['mode']) => {
    if (mode === draft.mode) return;
    const hosted = window.location.protocol === 'https:';
    const baseUrl =
      mode === config.mode
        ? config.baseUrl
        : mode === 'nivela'
          ? hosted
            ? window.location.origin
            : 'http://127.0.0.1:8080'
          : mode === 'juggluco'
            ? hosted
              ? `${window.location.origin}/juggluco`
              : 'http://192.168.1.50:17580'
            : draft.baseUrl;
    setDraft({ ...draft, mode, baseUrl });
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    onSave({
      ...draft,
      baseUrl: draft.baseUrl.trim().replace(/\/+$/, ''),
      lowLimitMgdl: Number(low),
      highLimitMgdl: Number(high),
    });
    ref.current?.close(); // al cerrarse así, el navegador devuelve el foco al botón
  };

  // El enlace nunca incluye el secreto: quien lo abra tendría permiso de escritura.
  const shareUrl = () => {
    const u = new URL(window.location.origin + window.location.pathname);
    u.searchParams.set('url', draft.baseUrl.trim());
    u.searchParams.set('unit', unit === 'mmol/L' ? 'mmol' : 'mgdl');
    return u.toString();
  };

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(shareUrl());
      setCopied(true);
    } catch {
      window.prompt('Copia este enlace:', shareUrl());
    }
  };

  return (
    <dialog
      ref={ref}
      onClose={(e) => {
        // Se desmonta al terminar la salida, no antes
        const running = e.currentTarget.getAnimations().map((a) => a.finished);
        void Promise.allSettled(running).then(onClose);
      }}
      {...{ closedby: 'any' }}
      aria-labelledby="settings-title"
      className="m-auto w-[calc(100%-2rem)] max-w-xl rounded-[36px] p-0"
      style={{ backgroundColor: 'var(--surface)', color: 'var(--ink)' }}
    >
      <form onSubmit={submit} className="p-[20px] sm:p-[36px]">
        <div className="flex items-start justify-between gap-4">
          <h1 id="settings-title" className="font-display min-w-0 text-[min(1.875rem,9.4vw)] font-semibold tracking-tight">
            Conexión y rango
          </h1>
          <button
            type="button"
            onClick={() => ref.current?.close()}
            aria-label="Cerrar"
            className="-mr-2 -mt-1 flex min-h-11 min-w-11 shrink-0 items-center justify-center rounded-full"
          >
            <X className="h-6 w-6" />
          </button>
        </div>

        <fieldset className="mt-6 min-w-0 space-y-2.5">
          <legend className="mb-2.5 text-[1.0625rem] font-semibold">¿De dónde vienen las lecturas?</legend>
          {SOURCES.map((s) => (
            <label
              key={s.mode}
              className="flex cursor-pointer items-center gap-4 rounded-3xl px-[20px] py-3.5"
              style={{
                backgroundColor: draft.mode === s.mode ? 'var(--surface-subtle)' : 'var(--canvas)',
              }}
            >
              <input
                type="radio"
                name="source"
                checked={draft.mode === s.mode}
                onChange={() => pickMode(s.mode)}
                className="h-5 w-5 shrink-0"
                style={{ accentColor: 'var(--accent)' }}
              />
              <span className="min-w-0">
                <span className="block text-[1.0625rem] font-semibold">{s.name}</span>
                <span className="block text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                  {s.hint}
                </span>
              </span>
            </label>
          ))}
        </fieldset>

        {draft.mode !== 'demo' && (
          <div className="mt-6 space-y-4">
            <label className="block text-[1.0625rem] font-semibold">
              Dirección
              <input
                type="url"
                required
                value={draft.baseUrl}
                onChange={(e) => setDraft({ ...draft, baseUrl: e.target.value })}
                className="field font-normal"
              />
            </label>
            <label className="block text-[1.0625rem] font-semibold">
              Secreto, si configuraste uno
              <input
                type="password"
                autoComplete="off"
                value={draft.apiSecret}
                onChange={(e) => setDraft({ ...draft, apiSecret: e.target.value })}
                className="field font-normal"
              />
            </label>
            {draft.mode === 'juggluco' && (
              <p className="text-[0.9375rem] leading-relaxed" style={{ color: 'var(--muted)' }}>
                En Juggluco: menú izquierdo, Ajustes, Intercambio de datos, Servidor web. Actívalo y desmarca «Solo
                local» para verlo desde otros dispositivos de tu red.
              </p>
            )}
          </div>
        )}

        <fieldset className="mt-6 min-w-0">
          <legend className="text-[1.0625rem] font-semibold">Tu rango, en mg/dL</legend>
          <div className="mt-1 grid grid-cols-[repeat(auto-fit,minmax(min(100%,7rem),1fr))] gap-4">
            <label className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
              Desde
              <input
                type="number"
                required
                min={55}
                max={110}
                value={low}
                onChange={(e) => setLow(e.target.value)}
                className="field tnum"
              />
            </label>
            <label className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
              Hasta
              <input
                type="number"
                required
                min={130}
                max={250}
                value={high}
                onChange={(e) => setHigh(e.target.value)}
                className="field tnum"
              />
            </label>
          </div>
        </fieldset>

        <div className="mt-8 flex flex-wrap items-center gap-3">
          <button type="submit" className="btn-primary">
            Guardar cambios
          </button>
          {draft.mode === 'juggluco' && (
            <button type="button" onClick={copy} className="btn-quiet">
              {copied ? 'Enlace copiado' : 'Copiar enlace'}
            </button>
          )}
        </div>
      </form>
    </dialog>
  );
}
