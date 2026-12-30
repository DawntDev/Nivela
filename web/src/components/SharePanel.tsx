import { Check, Copy } from 'lucide-react';
import { useCallback, useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import {
  createShare,
  isPublic,
  listShares,
  revokeShare,
  shareUrl,
  UnauthorizedError,
  type ShareLink,
  type Source,
} from '../lib/nivela';
import { SecretField } from './SecretField';

const EXPIRY = [
  { hours: 24, name: '1 día' },
  { hours: 24 * 7, name: '7 días' },
  { hours: 24 * 30, name: '30 días' },
  { hours: 24 * 90, name: '90 días' },
  { hours: 0, name: 'Hasta que lo revoque' },
];

const message = (e: unknown) => (e instanceof Error ? e.message : 'Algo falló. Inténtalo de nuevo.');

/** Enlaces de solo lectura para que alguien más vea los datos. */
export function SharePanel({ source, onSecret }: { source: Source; onSecret: (secret: string) => void }) {
  const [links, setLinks] = useState<ShareLink[] | null>(null);
  const [locked, setLocked] = useState(false);
  const [open, setOpen] = useState<boolean | null>(null);
  const [secret, setSecret] = useState('');
  const [secretError, setSecretError] = useState('');
  const [error, setError] = useState('');
  const [label, setLabel] = useState('');
  const [labelError, setLabelError] = useState('');
  const [hours, setHours] = useState(24 * 30);
  const [busy, setBusy] = useState(false);
  const [copiedPublic, setCopiedPublic] = useState<'no' | 'yes' | 'failed'>('no');
  const labelRef = useRef<HTMLInputElement | null>(null);
  const copyTimer = useRef(0);

  const load = useCallback(async () => {
    try {
      setLinks(await listShares(source));
      setLocked(false);
      setError('');
    } catch (e) {
      if (e instanceof UnauthorizedError) setLocked(true);
      else setError(message(e));
    }
  }, [source]);

  useEffect(() => {
    let alive = true;
    setOpen(null);
    void isPublic(source).then((pub) => {
      if (!alive) return;
      setOpen(pub);
      if (!pub) void load();
    });
    return () => {
      alive = false;
      window.clearTimeout(copyTimer.current);
    };
  }, [load, source]);

  const publicUrl = source.baseUrl.trim().replace(/\/+$/, '') || window.location.origin;

  const copyPublicUrl = async () => {
    window.clearTimeout(copyTimer.current);
    try {
      await navigator.clipboard.writeText(publicUrl);
      setCopiedPublic('yes');
      copyTimer.current = window.setTimeout(() => setCopiedPublic('no'), 2500);
    } catch {
      setCopiedPublic('failed');
    }
  };

  const unlock = async (e: FormEvent) => {
    e.preventDefault();
    if (!secret.trim()) return setSecretError('Escribe el secreto de tu servidor.');
    try {
      setLinks(await listShares({ ...source, apiSecret: secret }));
      setLocked(false);
      onSecret(secret.trim());
    } catch (err) {
      setSecretError(message(err));
    }
  };

  const create = async (e: FormEvent) => {
    e.preventDefault();
    if (busy) return;
    if (!label.trim()) {
      setLabelError('Escribe para quién es, así sabrás cuál revocar.');
      return labelRef.current?.focus();
    }
    setBusy(true);
    setError('');
    try {
      await createShare(source, label.trim(), hours || undefined);
      setLabel('');
      await load();
    } catch (err) {
      setError(message(err));
    }
    setBusy(false);
  };

  if (open === null) return null;

  if (open) {
    return (
      <Section id="share-title" title="Compartir">
        <div className="mt-3 space-y-3 rounded-3xl px-5 py-4 text-[0.9375rem]" style={{ backgroundColor: 'var(--surface-subtle)' }}>
          <p>
            <strong className="font-semibold">Tu servidor permite leer sin enlace.</strong> Quien esté en tu red puede ver tus
            datos aunque revoques el suyo. Se cierra con NIVELA_PUBLIC_READ=false en el servidor.
          </p>
          <div className="flex flex-wrap items-center gap-2">
            <button type="button" className="btn-quiet flex items-center gap-2" onClick={() => void copyPublicUrl()}>
              {copiedPublic === 'yes' ? (
                <Check aria-hidden="true" className="h-5 w-5 shrink-0" />
              ) : (
                <Copy aria-hidden="true" className="h-5 w-5 shrink-0" />
              )}
              {copiedPublic === 'yes' ? 'Enlace copiado' : 'Copiar enlace'}
            </button>
            <p role="status" className="text-[0.9375rem] font-semibold empty:hidden">
              {copiedPublic === 'failed' ? 'Cópialo a mano:' : ''}
            </p>
          </div>
          {copiedPublic === 'failed' && (
            <input readOnly value={publicUrl} aria-label="Enlace de tu servidor" onFocus={(e) => e.target.select()} className="field mt-0!" />
          )}
        </div>
      </Section>
    );
  }

  return (
    <Section id="share-title" title="Compartir">
      <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        Un enlace para que alguien vea tu glucosa sin poder cambiar nada. Solo abre donde se pueda llegar a tu servidor: si
        está en tu red, desde tu red.
      </p>

      {locked ? (
        <form onSubmit={(e) => void unlock(e)} noValidate className="mt-5 space-y-4" aria-label="Secreto para compartir">
          <SecretField
            id="share-secret"
            value={secret}
            error={secretError}
            onChange={(v) => {
              setSecret(v);
              setSecretError('');
            }}
          />
          <button type="submit" className="btn-quiet">
            Ver mis enlaces
          </button>
        </form>
      ) : (
        links && (
          <>
            {links.length > 0 && (
              <ul className="mt-5 space-y-3">
                {links.map((l) => (
                  <LinkRow
                    key={l.token}
                    link={l}
                    url={shareUrl(source, l.token)}
                    onRevoke={async () => {
                      await revokeShare(source, l.token);
                      setLinks((prev) => prev?.filter((x) => x.token !== l.token) ?? null);
                    }}
                  />
                ))}
              </ul>
            )}
            <form onSubmit={(e) => void create(e)} noValidate className="mt-5 space-y-4" aria-label="Enlace nuevo">
              <div>
                <label htmlFor="share-label" className="block text-[1.0625rem] font-semibold">
                  ¿Para quién es?
                </label>
                <input
                  ref={labelRef}
                  id="share-label"
                  type="text"
                  autoComplete="off"
                  maxLength={60}
                  required
                  value={label}
                  aria-invalid={Boolean(labelError)}
                  aria-describedby={labelError ? 'share-label-error' : undefined}
                  onChange={(e) => {
                    setLabel(e.target.value);
                    setLabelError('');
                  }}
                  className="field"
                />
                {labelError && (
                  <p id="share-label-error" className="mt-2 text-[0.9375rem] font-semibold">
                    {labelError}
                  </p>
                )}
              </div>
              <label className="block text-[1.0625rem] font-semibold">
                Funciona durante
                <select value={hours} onChange={(e) => setHours(Number(e.target.value))} className="field font-normal">
                  {EXPIRY.map((x) => (
                    <option key={x.hours} value={x.hours}>
                      {x.name}
                    </option>
                  ))}
                </select>
              </label>
              <button type="submit" className="btn-quiet" aria-disabled={busy}>
                {busy ? 'Creando…' : 'Crear enlace'}
              </button>
            </form>
          </>
        )
      )}
      <p role="alert" className="mt-3 text-[0.9375rem] font-semibold empty:hidden">
        {error}
      </p>
    </Section>
  );
}

function LinkRow({ link, url, onRevoke }: { link: ShareLink; url: string; onRevoke: () => Promise<void> }) {
  const [copied, setCopied] = useState<'no' | 'yes' | 'failed'>('no');
  const [asking, setAsking] = useState(false);
  const [error, setError] = useState('');
  const timer = useRef(0);
  const expires = link.expiresAt ? new Date(link.expiresAt) : null;
  const expired = Boolean(expires && expires.getTime() < Date.now());

  useEffect(() => () => window.clearTimeout(timer.current), []);

  const copy = async () => {
    window.clearTimeout(timer.current);
    try {
      await navigator.clipboard.writeText(url);
      setCopied('yes');
      timer.current = window.setTimeout(() => setCopied('no'), 2500);
    } catch {
      setCopied('failed'); // sin https no hay portapapeles: se enseña para copiarlo a mano
    }
  };
  const revoke = async () => {
    try {
      await onRevoke();
    } catch (e) {
      setError(message(e));
    }
  };

  return (
    <li className="rounded-3xl px-[18px] py-3.5" style={{ backgroundColor: 'var(--canvas)' }}>
      <p className="text-[1.0625rem] font-semibold [overflow-wrap:anywhere]">{link.label}</p>
      <p className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        {!expires
          ? 'No caduca'
          : `${expired ? 'Caducó' : 'Caduca'} el ${expires.toLocaleDateString('es-MX', { day: 'numeric', month: 'long' })}, ${expires.toLocaleTimeString('es-MX', { hour: '2-digit', minute: '2-digit', hour12: false })}`}
      </p>
      <div className="mt-2 flex flex-wrap items-center gap-2">
        {asking ? (
          <>
            <p className="w-full text-[0.9375rem]">Quien tenga este enlace dejará de poder usarlo.</p>
            <button type="button" autoFocus className="btn-primary" onClick={() => void revoke()}>
              Revocar enlace
            </button>
            <button type="button" className="btn-quiet" onClick={() => setAsking(false)}>
              Conservar
            </button>
          </>
        ) : (
          <>
            {!expired && (
              <button
                type="button"
                className="btn-quiet flex items-center gap-2"
                aria-label={`Copiar el enlace de ${link.label}`}
                onClick={() => void copy()}
              >
                {copied === 'yes' ? <Check aria-hidden="true" className="h-5 w-5 shrink-0" /> : <Copy aria-hidden="true" className="h-5 w-5 shrink-0" />}
                Copiar enlace
              </button>
            )}
            <button
              type="button"
              className="min-h-12 rounded-full px-3 font-semibold underline"
              aria-label={`Revocar el enlace de ${link.label}`}
              onClick={() => {
                setError('');
                setAsking(true);
              }}
            >
              Revocar
            </button>
          </>
        )}
        <p role="status" className="text-[0.9375rem] font-semibold empty:hidden">
          {copied === 'yes' ? 'Copiado' : copied === 'failed' ? 'Cópialo a mano:' : ''}
        </p>
        {copied === 'failed' && (
          <input readOnly value={url} aria-label={`Enlace de ${link.label}`} onFocus={(e) => e.target.select()} className="field mt-0!" />
        )}
        <p role="alert" className="w-full text-[0.9375rem] font-semibold empty:hidden">
          {error}
        </p>
      </div>
    </li>
  );
}

function Section({ id, title, children }: { id: string; title: string; children: ReactNode }) {
  return (
    <section aria-labelledby={id} className="mt-9">
      <h2 id={id} className="font-display text-2xl font-semibold tracking-tight">
        {title}
      </h2>
      {children}
    </section>
  );
}
