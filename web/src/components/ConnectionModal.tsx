import { Check, ChevronRight, Lock } from 'lucide-react';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { listShares, UnauthorizedError } from '../lib/nivela';
import type { ConnectionConfig } from '../types';
import { BackupPanel } from './BackupPanel';
import { Dialog } from './Dialog';
import { ForecastPanel } from './ForecastPanel';
import { PairDevicePanel } from './PairDevicePanel';
import { SecretField } from './SecretField';
import { SensorsPanel } from './SensorsPanel';
import { SharePanel } from './SharePanel';

interface ConnectionModalProps {
  config: ConnectionConfig;
  onClose: () => void;
  onSecret: (secret: string) => void;
  /** Falta si el servidor es anterior a este ajuste. */
  personalForecast?: boolean;
  onForecastChanged: () => Promise<void>;
}

const message = (e: unknown) => (e instanceof Error ? e.message : 'Algo falló. Inténtalo de nuevo.');

export function ConnectionModal({ config, onClose, onSecret, personalForecast, onForecastChanged }: ConnectionModalProps) {
  const ref = useRef<HTMLDialogElement | null>(null);
  const [unlocked, setUnlocked] = useState(Boolean(config.apiSecret.trim()));
  const [secret, setSecret] = useState('');
  const [secretError, setSecretError] = useState('');
  const [checking, setChecking] = useState(false);
  const [advanced, setAdvanced] = useState(false);

  // Verifica si el secreto guardado sigue siendo válido; si no, pide uno solo arriba.
  useEffect(() => {
    if (config.mode === 'demo' || config.shareToken) return;
    let alive = true;
    listShares(config).then(
      () => alive && setUnlocked(true),
      (e: unknown) => {
        if (alive && e instanceof UnauthorizedError) setUnlocked(false);
      }
    );
    return () => {
      alive = false;
    };
  }, [config]);

  const unlock = async (e: FormEvent) => {
    e.preventDefault();
    const trimmed = secret.trim();
    if (!trimmed) return setSecretError('Escribe el secreto de tu servidor.');
    setChecking(true);
    setSecretError('');
    try {
      await listShares({ ...config, apiSecret: trimmed });
      setUnlocked(true);
      setSecret('');
      onSecret(trimmed);
    } catch (err) {
      setSecretError(message(err));
    }
    setChecking(false);
  };

  return (
    <Dialog ref={ref} id="settings-title" title="Configuración" onClose={onClose}>
      {config.mode === 'demo' ? (
        <p className="mt-4 text-[1.0625rem]">
          Estás viendo datos inventados. Para ver los tuyos, escribe la dirección de tu servidor en NIVELA_URL, dentro de
          web/.env.
        </p>
      ) : (
        <>
          {!config.shareToken &&
            (unlocked ? (
              <>
                <div
                  className="mt-4 flex flex-wrap items-center justify-between gap-3 rounded-3xl px-4 py-3 text-[0.9375rem]"
                  style={{ backgroundColor: 'var(--surface-subtle)' }}
                >
                  <span className="flex items-center gap-2 font-semibold">
                    <Check aria-hidden="true" className="h-4 w-4 shrink-0" />
                    Acceso completo guardado en este dispositivo
                  </span>
                  {config.apiSecret && (
                    <button
                      type="button"
                      className="text-[0.875rem] font-semibold underline"
                      onClick={() => {
                        onSecret('');
                        setUnlocked(false);
                      }}
                    >
                      Olvidar clave
                    </button>
                  )}
                </div>
                <PairDevicePanel source={config} onSecret={onSecret} />
                <SharePanel source={config} onSecret={onSecret} />
                {personalForecast !== undefined && (
                  <ForecastPanel
                    source={config}
                    on={personalForecast}
                    onChanged={onForecastChanged}
                    onLocked={() => setUnlocked(false)}
                  />
                )}
              </>
            ) : (
              <section aria-labelledby="unlock-title" className="mt-6">
                <h2 id="unlock-title" className="flex items-center gap-2 font-display text-2xl font-semibold tracking-tight">
                  <Lock aria-hidden="true" className="h-5 w-5 shrink-0" />
                  Desbloquear este dispositivo
                </h2>
                <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                  Sin el secreto solo puedes ver tu glucosa y reportes. Al escribirlo{' '}
                  <strong className="font-semibold" style={{ color: 'var(--ink)' }}>
                    una sola vez
                  </strong>{' '}
                  queda guardado en este navegador para:
                </p>
                <ul
                  className="mt-3 list-disc space-y-1 rounded-3xl py-3.5 pl-9 pr-5 text-[0.9375rem]"
                  style={{ backgroundColor: 'var(--surface-subtle)' }}
                >
                  <li>Subir o borrar eventos (comidas, insulina, ejercicio y calibraciones).</li>
                  <li>Conectar teléfonos o nodos Mesh por QR y revocar su acceso.</li>
                  <li>Crear o revocar enlaces compartidos para familia o médico.</li>
                  <li>Administrar sensores y nodos conectados a tu servidor.</li>
                </ul>
                <form onSubmit={(e) => void unlock(e)} noValidate className="mt-4 space-y-4">
                  <SecretField
                    id="settings-secret"
                    value={secret}
                    error={secretError}
                    onChange={(v) => {
                      setSecret(v);
                      setSecretError('');
                    }}
                  />
                  <button type="submit" className="btn-primary" aria-disabled={checking}>
                    {checking ? 'Comprobando…' : 'Desbloquear'}
                  </button>
                </form>
              </section>
            ))}
          <SensorsPanel source={config} />
          {!config.shareToken && unlocked && (
            <details className="advanced mt-10" onToggle={(e) => setAdvanced(e.currentTarget.open)}>
              <summary className="flex min-h-11 cursor-pointer list-none items-center gap-2 rounded-2xl text-[1.0625rem] font-semibold">
                <ChevronRight aria-hidden="true" className="advanced-arrow h-5 w-5 shrink-0" />
                Opciones avanzadas
              </summary>
              {/* La lista se pide al abrir, no cada vez que se entra a Configuración */}
              {advanced && <BackupPanel source={config} onLocked={() => setUnlocked(false)} />}
            </details>
          )}
        </>
      )}
    </Dialog>
  );
}
