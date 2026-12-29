import { useRef, useState, type FormEvent } from 'react';
import type { ConnectionConfig, GlucoseUnit } from '../types';
import { Dialog } from './Dialog';
import { DevicesPanel, SharePanel } from './SharePanel';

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
  const [copied, setCopied] = useState(false);
  const connected = config.mode === 'nivela';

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
    onSave({ ...draft, baseUrl: draft.baseUrl.trim().replace(/\/+$/, '') });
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
    <Dialog ref={ref} id="settings-title" title="Configuración" onClose={onClose}>
      <form onSubmit={submit}>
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

      {/* Sobre la conexión guardada, no la que se está editando arriba */}
      {connected && draft.mode === 'nivela' && (
        <>
          {!config.shareToken && (
            <SharePanel
              source={config}
              onSecret={(apiSecret) => {
                setDraft((d) => ({ ...d, apiSecret }));
                onSave({ ...config, apiSecret });
              }}
            />
          )}
          <DevicesPanel source={config} />
        </>
      )}
    </Dialog>
  );
}
