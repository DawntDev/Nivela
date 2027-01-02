import { Download } from 'lucide-react';
import { useEffect, useState } from 'react';
import { downloadBackup, downloadServerBackup, listBackups, UnauthorizedError, type PhoneBackup, type Source } from '../lib/nivela';

interface Props {
  source: Source;
  onLocked: () => void;
}

const message = (e: unknown) => (e instanceof Error ? e.message : 'Algo falló. Inténtalo de nuevo.');

const when = (ms: number) =>
  new Date(ms).toLocaleString('es-MX', { day: 'numeric', month: 'short', year: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false });

const size = (bytes: number) =>
  bytes < 1024 * 1024
    ? `${Math.max(1, Math.round(bytes / 1024))} kB`
    : `${(bytes / 1024 / 1024).toLocaleString('es-MX', { maximumFractionDigits: 1 })} MB`;

/** Los respaldos que mandan los teléfonos y una copia de la base de este servidor. */
export function BackupPanel({ source, onLocked }: Props) {
  const [backups, setBackups] = useState<PhoneBackup[] | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');

  useEffect(() => {
    let alive = true;
    listBackups(source).then(
      (found) => alive && setBackups(found),
      (e: unknown) => {
        if (!alive) return;
        if (e instanceof UnauthorizedError) onLocked();
        else setError(message(e));
      }
    );
    return () => {
      alive = false;
    };
    // onLocked cambia en cada dibujo; solo importa a qué servidor se pregunta
  }, [source]);

  const run = async (id: string, download: () => Promise<void>) => {
    if (busy) return;
    setBusy(id);
    setError('');
    try {
      await download();
    } catch (e) {
      if (e instanceof UnauthorizedError) onLocked();
      setError(message(e));
    }
    setBusy('');
  };

  return (
    <section aria-labelledby="backup-title" className="mt-3">
      <h2 id="backup-title" className="font-display text-2xl font-semibold tracking-tight">
        Respaldo
      </h2>
      <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        Incluye tu historial y tus claves: no lo compartas.
      </p>

      <h3 className="mt-5 text-[1.0625rem] font-semibold">App del teléfono</h3>
      {backups?.length === 0 && (
        <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
          Todavía no hay ninguno. Actívalo en la app: Ajustes → Avanzado → Respaldo.
        </p>
      )}
      {backups !== null && backups.length > 0 && (
        <>
          <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            Para recuperar uno, ábrelo en la app: Ajustes → Avanzado → Respaldo.
          </p>
          <ul className="mt-3 space-y-2.5">
            {backups.map((b) => (
              <Row
                key={b.id}
                title={when(b.createdMs)}
                detail={[b.label, size(b.size)].filter(Boolean).join(' · ')}
                busy={busy === b.id}
                onDownload={() => void run(b.id, () => downloadBackup(source, b))}
              />
            ))}
          </ul>
        </>
      )}

      <h3 className="mt-5 text-[1.0625rem] font-semibold">Este servidor</h3>
      <ul className="mt-3">
        <Row
          title="Base de datos"
          detail="Lecturas, registros y accesos, tal como están ahora"
          busy={busy === 'server'}
          onDownload={() => void run('server', () => downloadServerBackup(source))}
        />
      </ul>

      <p role="alert" className="mt-3 text-[0.9375rem] font-semibold empty:hidden">
        {error}
      </p>
    </section>
  );
}

function Row({ title, detail, busy, onDownload }: { title: string; detail: string; busy: boolean; onDownload: () => void }) {
  return (
    <li
      className="flex flex-wrap items-center justify-end gap-x-3 gap-y-2 rounded-3xl px-[18px] py-3"
      style={{ backgroundColor: 'var(--surface-subtle)' }}
    >
      <div className="min-w-[11rem] flex-1">
        <p className="text-[1rem] font-semibold">{title}</p>
        <p className="text-[0.875rem] [overflow-wrap:anywhere]" style={{ color: 'var(--muted)' }}>
          {detail}
        </p>
      </div>
      <button
        type="button"
        className="btn-quiet flex items-center gap-1.5 text-sm !bg-[var(--surface)]"
        aria-label={`Descargar: ${title}`}
        aria-disabled={busy}
        onClick={onDownload}
      >
        <Download aria-hidden="true" className="h-4 w-4" />
        {busy ? 'Descargando…' : 'Descargar'}
      </button>
    </li>
  );
}
