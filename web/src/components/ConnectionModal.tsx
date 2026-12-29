import { useState } from 'react';
import { Check, Copy, Link2, Radio, Sparkles, X } from 'lucide-react';
import type { ConnectionConfig, GlucoseUnit } from '../types';

interface ConnectionModalProps {
  open: boolean;
  config: ConnectionConfig;
  unit: GlucoseUnit;
  onClose: () => void;
  onSave: (next: ConnectionConfig) => void;
}

export function ConnectionModal({
  open,
  config,
  unit,
  onClose,
  onSave,
}: ConnectionModalProps) {
  const [draft, setDraft] = useState<ConnectionConfig>(config);
  const [copied, setCopied] = useState(false);

  if (!open) return null;

  const shareUrl = (() => {
    if (typeof window === 'undefined') return '';
    const u = new URL(window.location.href);
    u.search = '';
    if (draft.mode === 'juggluco' && draft.baseUrl.trim()) {
      u.searchParams.set('url', draft.baseUrl.trim());
    }
    if (draft.apiSecret.trim()) {
      u.searchParams.set('secret', draft.apiSecret.trim());
    }
    u.searchParams.set('unit', unit === 'mmol/L' ? 'mmol' : 'mgdl');
    return u.toString();
  })();

  const handleCopyShare = async () => {
    try {
      await navigator.clipboard.writeText(shareUrl);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      // Fallback ignored
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center p-4"
      style={{ backgroundColor: 'rgba(10, 17, 15, 0.56)', backdropFilter: 'blur(4px)' }}
      onClick={onClose}
    >
      <div
        className="w-full max-w-lg rounded-2xl border p-6 shadow-xl"
        style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)' }}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between gap-4">
          <div>
            <h2 className="text-lg font-bold tracking-tight">Conexión y enlace compartible</h2>
            <p className="mt-0.5 text-xs" style={{ color: 'var(--muted)' }}>
              Compatible con cualquier sensor conectado a Juggluco (Libre, Dexcom, Sibionics, AiDEX X, Accu-Chek…).
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="rounded-lg p-1.5 transition hover:opacity-75"
            style={{ color: 'var(--muted)' }}
            aria-label="Cerrar"
          >
            <X className="h-5 w-5" />
          </button>
        </div>

        {/* Source switch */}
        <div
          className="mt-5 grid grid-cols-2 gap-2 rounded-xl p-1"
          style={{ backgroundColor: 'var(--surface-subtle)' }}
        >
          <button
            type="button"
            onClick={() => setDraft({ ...draft, mode: 'juggluco' })}
            className="flex items-center justify-center gap-2 rounded-lg px-3 py-2 text-sm font-semibold transition"
            style={{
              backgroundColor: draft.mode === 'juggluco' ? 'var(--surface)' : 'transparent',
              color: draft.mode === 'juggluco' ? 'var(--ink)' : 'var(--muted)',
              boxShadow: draft.mode === 'juggluco' ? '0 1px 3px rgba(0,0,0,0.08)' : 'none',
            }}
          >
            <Radio className="h-4 w-4" />
            Juggluco en vivo
          </button>
          <button
            type="button"
            onClick={() => setDraft({ ...draft, mode: 'demo' })}
            className="flex items-center justify-center gap-2 rounded-lg px-3 py-2 text-sm font-semibold transition"
            style={{
              backgroundColor: draft.mode === 'demo' ? 'var(--surface)' : 'transparent',
              color: draft.mode === 'demo' ? 'var(--ink)' : 'var(--muted)',
              boxShadow: draft.mode === 'demo' ? '0 1px 3px rgba(0,0,0,0.08)' : 'none',
            }}
          >
            <Sparkles className="h-4 w-4" />
            Modo demo
          </button>
        </div>

        {draft.mode === 'juggluco' && (
          <div className="mt-4 space-y-3">
            <label className="block">
              <span className="text-xs font-semibold" style={{ color: 'var(--muted)' }}>
                URL del servidor web de Juggluco
              </span>
              <input
                type="url"
                value={draft.baseUrl}
                onChange={(e) => setDraft({ ...draft, baseUrl: e.target.value })}
                placeholder="http://192.168.1.50:17580"
                className="font-mono-num mt-1 w-full rounded-xl border px-3 py-2 text-sm outline-none focus:ring-2"
                style={{
                  backgroundColor: 'var(--canvas)',
                  borderColor: 'var(--border)',
                  color: 'var(--ink)',
                }}
              />
            </label>

            <label className="block">
              <span className="text-xs font-semibold" style={{ color: 'var(--muted)' }}>
                api_secret (opcional)
              </span>
              <input
                type="password"
                value={draft.apiSecret}
                onChange={(e) => setDraft({ ...draft, apiSecret: e.target.value })}
                placeholder="Déjalo vacío si no configuraste secreto"
                className="font-mono-num mt-1 w-full rounded-xl border px-3 py-2 text-sm outline-none"
                style={{
                  backgroundColor: 'var(--canvas)',
                  borderColor: 'var(--border)',
                  color: 'var(--ink)',
                }}
              />
            </label>

            <div
              className="rounded-xl border p-3 text-xs leading-relaxed"
              style={{
                backgroundColor: 'var(--surface-subtle)',
                borderColor: 'var(--border)',
                color: 'var(--muted)',
              }}
            >
              <strong style={{ color: 'var(--ink)' }}>En Juggluco (Android):</strong> Menú izquierdo →
              Ajustes → Intercambio de datos → <em>Servidor web</em> → Activar (puerto{' '}
              <span className="font-mono-num">17580</span>). Desmarca <em>Solo local</em> para abrirlo
              desde otros dispositivos en tu red.
            </div>
          </div>
        )}

        {/* Target range */}
        <div className="mt-4 grid grid-cols-2 gap-3">
          <label className="block">
            <span className="text-xs font-semibold" style={{ color: 'var(--muted)' }}>
              Límite bajo (mg/dL)
            </span>
            <input
              type="number"
              min={50}
              max={110}
              value={draft.lowLimitMgdl}
              onChange={(e) =>
                setDraft({ ...draft, lowLimitMgdl: Number(e.target.value) || 70 })
              }
              className="font-mono-num mt-1 w-full rounded-xl border px-3 py-2 text-sm"
              style={{
                backgroundColor: 'var(--canvas)',
                borderColor: 'var(--border)',
                color: 'var(--ink)',
              }}
            />
          </label>
          <label className="block">
            <span className="text-xs font-semibold" style={{ color: 'var(--muted)' }}>
              Límite alto (mg/dL)
            </span>
            <input
              type="number"
              min={130}
              max={300}
              value={draft.highLimitMgdl}
              onChange={(e) =>
                setDraft({ ...draft, highLimitMgdl: Number(e.target.value) || 180 })
              }
              className="font-mono-num mt-1 w-full rounded-xl border px-3 py-2 text-sm"
              style={{
                backgroundColor: 'var(--canvas)',
                borderColor: 'var(--border)',
                color: 'var(--ink)',
              }}
            />
          </label>
        </div>

        {/* Shareable URL */}
        {draft.mode === 'juggluco' && draft.baseUrl.trim() && (
          <div className="mt-4">
            <span className="text-xs font-semibold" style={{ color: 'var(--muted)' }}>
              Enlace directo para compartir esta vista
            </span>
            <div className="mt-1 flex items-center gap-2">
              <div
                className="font-mono-num flex-1 truncate rounded-xl border px-3 py-2 text-xs"
                style={{
                  backgroundColor: 'var(--canvas)',
                  borderColor: 'var(--border)',
                  color: 'var(--muted)',
                }}
              >
                <Link2 className="mr-1.5 inline h-3.5 w-3.5" />
                {shareUrl}
              </div>
              <button
                type="button"
                onClick={handleCopyShare}
                className="flex items-center gap-1.5 rounded-xl border px-3 py-2 text-xs font-semibold transition"
                style={{
                  borderColor: 'var(--border)',
                  backgroundColor: 'var(--surface-subtle)',
                  color: 'var(--ink)',
                }}
              >
                {copied ? <Check className="h-3.5 w-3.5" /> : <Copy className="h-3.5 w-3.5" />}
                {copied ? 'Copiado' : 'Copiar'}
              </button>
            </div>
          </div>
        )}

        <div className="mt-6 flex justify-end gap-2">
          <button
            type="button"
            onClick={onClose}
            className="rounded-xl border px-4 py-2 text-sm font-semibold"
            style={{ borderColor: 'var(--border)', color: 'var(--muted)' }}
          >
            Cancelar
          </button>
          <button
            type="button"
            onClick={() => {
              onSave(draft);
              onClose();
            }}
            className="rounded-xl px-4 py-2 text-sm font-semibold text-white transition hover:brightness-110"
            style={{ backgroundColor: 'var(--accent)' }}
          >
            Guardar cambios
          </button>
        </div>
      </div>
    </div>
  );
}
