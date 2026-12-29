import { Check, Copy, QrCode, RefreshCw, Smartphone, Wifi } from 'lucide-react';
import QRCode from 'qrcode';
import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import {
  createPairCode,
  listPairedDevices,
  revokePairedDevice,
  UnauthorizedError,
  type PairCodeResponse,
  type PairedDevice,
  type Source,
} from '../lib/nivela';
import { SecretField } from './SecretField';

const message = (e: unknown) => (e instanceof Error ? e.message : 'Algo falló. Inténtalo de nuevo.');

function formatCountdown(expiresAt: string, nowMs: number): string {
  const diff = Math.max(0, Math.floor((new Date(expiresAt).getTime() - nowMs) / 1000));
  if (diff <= 0) return 'Caducado';
  const m = Math.floor(diff / 60);
  const s = diff % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

function formatShortDate(iso?: string): string {
  if (!iso) return 'Sin uso aún';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return `${d.toLocaleDateString('es-MX', { day: 'numeric', month: 'short' })}, ${d.toLocaleTimeString('es-MX', {
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })}`;
}

/** Genera un QR de un solo uso para vincular la app Android/iOS o un nodo Mesh sin teclear URLs ni secretos. */
export function PairDevicePanel({ source, onSecret }: { source: Source; onSecret: (secret: string) => void }) {
  const [devices, setDevices] = useState<PairedDevice[] | null>(null);
  const [locked, setLocked] = useState(false);
  const [secret, setSecret] = useState('');
  const [secretError, setSecretError] = useState('');
  const [error, setError] = useState('');
  const [role, setRole] = useState<'phone' | 'mesh'>('phone');
  const [label, setLabel] = useState('');
  const [room, setRoom] = useState('');
  const [busy, setBusy] = useState(false);
  const [pair, setPair] = useState<PairCodeResponse | null>(null);
  const [qrSvg, setQrSvg] = useState('');
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [copied, setCopied] = useState(false);
  const copyTimer = useRef(0);

  const loadDevices = useCallback(async () => {
    try {
      const list = await listPairedDevices(source);
      setDevices(list.filter((d) => d.active));
      setLocked(false);
      setError('');
    } catch (e) {
      if (e instanceof UnauthorizedError) setLocked(true);
      else setError(message(e));
    }
  }, [source]);

  useEffect(() => {
    void loadDevices();
    return () => window.clearTimeout(copyTimer.current);
  }, [loadDevices]);

  useEffect(() => {
    if (!pair) return;
    let alive = true;
    QRCode.toString(pair.qrUri, {
      type: 'svg',
      margin: 2,
      errorCorrectionLevel: 'M',
      color: { dark: '#0B1120', light: '#FFFFFF' },
    }).then(
      (svg) => alive && setQrSvg(svg),
      () => alive && setQrSvg('')
    );
    const id = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => {
      alive = false;
      window.clearInterval(id);
    };
  }, [pair]);

  const unlock = async (e: FormEvent) => {
    e.preventDefault();
    if (!secret.trim()) return setSecretError('Escribe el secreto de tu servidor.');
    try {
      const list = await listPairedDevices({ ...source, apiSecret: secret.trim() });
      setDevices(list.filter((d) => d.active));
      setLocked(false);
      onSecret(secret.trim());
    } catch (err) {
      setSecretError(message(err));
    }
  };

  const generate = async (e?: FormEvent) => {
    e?.preventDefault();
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      const next = await createPairCode(source, {
        role,
        label: label.trim(),
        room: role === 'mesh' ? room.trim() : '',
        ttlMinutes: 5,
      });
      setPair(next);
      setNowMs(Date.now());
      setCopied(false);
    } catch (err) {
      if (err instanceof UnauthorizedError) setLocked(true);
      else setError(message(err));
    }
    setBusy(false);
  };

  const copyCode = async () => {
    if (!pair) return;
    window.clearTimeout(copyTimer.current);
    try {
      await navigator.clipboard.writeText(pair.code);
      setCopied(true);
      copyTimer.current = window.setTimeout(() => setCopied(false), 2500);
    } catch {
      // Sin portapapeles HTTPS el código ya se muestra en texto grande
    }
  };

  const expired = Boolean(pair && new Date(pair.expiresAt).getTime() <= nowMs);

  return (
    <section aria-labelledby="pair-title" className="mt-6">
      <h2 id="pair-title" className="font-display text-2xl font-semibold tracking-tight">
        Conectar teléfono o nodo
      </h2>
      <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        Escanea el QR desde la app Nivela en tu teléfono para conectarlo en un paso, sin escribir URLs ni claves. Caduca en
        5 minutos y sirve una sola vez.
      </p>

      {locked ? (
        <form onSubmit={(e) => void unlock(e)} noValidate className="mt-5 space-y-4" aria-label="Secreto para vincular">
          <SecretField
            id="pair-secret"
            value={secret}
            error={secretError}
            onChange={(v) => {
              setSecret(v);
              setSecretError('');
            }}
          />
          <button type="submit" className="btn-quiet">
            Desbloquear vinculación QR
          </button>
        </form>
      ) : (
        <>
          <form onSubmit={(e) => void generate(e)} className="mt-5 space-y-4" aria-label="Generar código QR">
            <div className="flex flex-wrap gap-2" role="radiogroup" aria-label="Tipo de dispositivo">
              <button
                type="button"
                role="radio"
                aria-checked={role === 'phone'}
                onClick={() => setRole('phone')}
                className={`${role === 'phone' ? 'btn-primary' : 'btn-quiet'} flex items-center gap-2`}
              >
                <Smartphone aria-hidden="true" className="h-4 w-4 shrink-0" />
                Teléfono
              </button>
              <button
                type="button"
                role="radio"
                aria-checked={role === 'mesh'}
                onClick={() => setRole('mesh')}
                className={`${role === 'mesh' ? 'btn-primary' : 'btn-quiet'} flex items-center gap-2`}
              >
                <Wifi aria-hidden="true" className="h-4 w-4 shrink-0" />
                Nodo Mesh
              </button>
            </div>

            <div className="grid gap-3 sm:grid-cols-2">
              <label className="block text-[0.9375rem] font-semibold">
                Nombre (opcional)
                <input
                  type="text"
                  maxLength={50}
                  placeholder={role === 'phone' ? 'Mi teléfono' : 'Raspberry Recámara'}
                  value={label}
                  onChange={(e) => setLabel(e.target.value)}
                  className="field font-normal"
                />
              </label>
              {role === 'mesh' && (
                <label className="block text-[0.9375rem] font-semibold">
                  Habitación (opcional)
                  <input
                    type="text"
                    maxLength={40}
                    placeholder="Recámara, Oficina…"
                    value={room}
                    onChange={(e) => setRoom(e.target.value)}
                    className="field font-normal"
                  />
                </label>
              )}
            </div>

            <button type="submit" className="btn-primary flex items-center gap-2" aria-disabled={busy}>
              <QrCode aria-hidden="true" className="h-5 w-5 shrink-0" />
              {busy ? 'Generando…' : pair ? 'Generar nuevo QR' : 'Mostrar código QR'}
            </button>
          </form>

          {pair && (
            <div className="mt-5 rounded-3xl p-5" style={{ backgroundColor: 'var(--canvas)' }}>
              <div className="flex flex-col items-center gap-4 sm:flex-row sm:items-start">
                <div
                  className="h-44 w-44 shrink-0 overflow-hidden rounded-2xl bg-white p-2 shadow-sm"
                  style={{ opacity: expired ? 0.35 : 1 }}
                  aria-label="Código QR de vinculación Nivela"
                  dangerouslySetInnerHTML={{ __html: qrSvg }}
                />
                <div className="min-w-0 flex-1 text-center sm:text-left">
                  <p className="text-[0.875rem] font-semibold uppercase tracking-wider" style={{ color: 'var(--muted)' }}>
                    Código de un solo uso
                  </p>
                  <p className="mt-1 font-mono text-3xl font-bold tracking-[0.18em]">{pair.code}</p>
                  <p className="mt-1 text-[0.9375rem]" style={{ color: expired ? 'var(--urgent)' : 'var(--muted)' }}>
                    {expired ? 'Este código caducó. Genera uno nuevo.' : `Caduca en ${formatCountdown(pair.expiresAt, nowMs)}`}
                  </p>
                  <p className="mt-1 truncate text-[0.875rem]" style={{ color: 'var(--muted)' }}>
                    {pair.serverUrl}
                  </p>
                  <div className="mt-3 flex flex-wrap justify-center gap-2 sm:justify-start">
                    {!expired && (
                      <button type="button" className="btn-quiet flex items-center gap-2" onClick={() => void copyCode()}>
                        {copied ? <Check aria-hidden="true" className="h-4 w-4" /> : <Copy aria-hidden="true" className="h-4 w-4" />}
                        {copied ? 'Copiado' : 'Copiar código'}
                      </button>
                    )}
                    <button type="button" className="btn-quiet flex items-center gap-2" onClick={() => void generate()}>
                      <RefreshCw aria-hidden="true" className="h-4 w-4" />
                      Otro QR
                    </button>
                  </div>
                </div>
              </div>
            </div>
          )}

          {devices && devices.length > 0 && (
            <div className="mt-5">
              <h3 className="text-[1.0625rem] font-semibold">Dispositivos vinculados</h3>
              <ul className="mt-3 space-y-3">
                {devices.map((d) => (
                  <PairedDeviceRow
                    key={d.deviceId}
                    device={d}
                    onRevoke={async () => {
                      await revokePairedDevice(source, d.deviceId);
                      setDevices((prev) => prev?.filter((x) => x.deviceId !== d.deviceId) ?? null);
                    }}
                  />
                ))}
              </ul>
            </div>
          )}
        </>
      )}

      <p role="alert" className="mt-3 text-[0.9375rem] font-semibold empty:hidden">
        {error}
      </p>
    </section>
  );
}

function PairedDeviceRow({ device, onRevoke }: { device: PairedDevice; onRevoke: () => Promise<void> }) {
  const [asking, setAsking] = useState(false);
  const [error, setError] = useState('');

  const revoke = async () => {
    try {
      await onRevoke();
    } catch (e) {
      setError(message(e));
    }
  };

  return (
    <li className="rounded-3xl px-[18px] py-3.5" style={{ backgroundColor: 'var(--canvas)' }}>
      <p className="text-[1.0625rem] font-semibold [overflow-wrap:anywhere]">
        {device.label || (device.role === 'mesh' ? 'Nodo Mesh' : 'Teléfono Nivela')}
      </p>
      <p className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        {[device.role === 'mesh' ? 'Nodo Mesh' : 'Teléfono', device.room, `Último uso: ${formatShortDate(device.lastUsedAt ?? device.createdAt)}`]
          .filter(Boolean)
          .join(' · ')}
      </p>
      <div className="mt-2 flex flex-wrap items-center gap-2">
        {asking ? (
          <>
            <p className="w-full text-[0.9375rem]">Este dispositivo dejará de poder leer o subir datos.</p>
            <button type="button" autoFocus className="btn-primary" onClick={() => void revoke()}>
              Revocar acceso
            </button>
            <button type="button" className="btn-quiet" onClick={() => setAsking(false)}>
              Conservar
            </button>
          </>
        ) : (
          <button
            type="button"
            className="min-h-11 rounded-full px-3 font-semibold underline"
            onClick={() => {
              setError('');
              setAsking(true);
            }}
          >
            Revocar
          </button>
        )}
        <p role="alert" className="w-full text-[0.9375rem] font-semibold empty:hidden">
          {error}
        </p>
      </div>
    </li>
  );
}
