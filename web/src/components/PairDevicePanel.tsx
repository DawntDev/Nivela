import { Check, Copy, QrCode, RefreshCw, Smartphone, Terminal, Trash2, Wifi } from 'lucide-react';
import QRCode from 'qrcode';
import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import {
  createPairCode,
  deleteMeshNode,
  fetchLatestMeshVersion,
  getMeshTopology,
  isNewerVersion,
  listPairedDevices,
  requestNodeUpdate,
  revokePairedDevice,
  UnauthorizedError,
  type MeshNode,
  type PairCodeResponse,
  type PairedDevice,
  type Source,
} from '../lib/nivela';
import { MeshLed, MeshWifiSignal, bluetoothStopped, hearsSensor, resolveMeshStatus, type MeshLedState } from './MeshStatus';
import { SecretField } from './SecretField';

type MeshPlatform = 'windows' | 'linux' | 'macos';

const isMeshRole = (r?: string) => r === 'mesh' || r === 'mesh-node';
const isPhoneAdminRole = (r?: string) => r === 'phone-admin' || r === 'admin';
const roleLabel = (r?: string) => (isMeshRole(r) ? 'Nodo Mesh' : isPhoneAdminRole(r) ? 'Teléfono (Admin)' : 'Teléfono');

function meshInstallCommand(platform: MeshPlatform, serverUrl: string, code: string): string {
  const srv = serverUrl.trim().replace(/\/+$/, '');
  if (platform === 'windows') {
    return `Set-ExecutionPolicy -Scope Process -ExecutionPolicy RemoteSigned -Force; irm "https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-windows.ps1" -OutFile "$env:TEMP\\install-windows.ps1"; & "$env:TEMP\\install-windows.ps1" -Server "${srv}" -Code "${code}"`;
  }
  if (platform === 'linux') {
    return `curl -fsSL https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-linux.sh | sudo bash -s -- --server "${srv}" --code "${code}"`;
  }
  return `curl -fsSL https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-macos.sh | bash -s -- --server "${srv}" --code "${code}"`;
}

const canUpdate = (n: MeshNode) => (n.capabilities ?? '').split(',').some((c) => c.trim() === 'update');
const isUpdating = (n: MeshNode) => n.task?.status === 'pending' || n.task?.status === 'running';
const needsUpdate = (n: MeshNode, latestVersion: string | null) => {
  if (!canUpdate(n) || isUpdating(n)) return false;
  if (n.task?.status === 'done') return false;
  if (latestVersion && n.version && !isNewerVersion(latestVersion, n.version)) return false;
  return true;
};

/** Cómo va la actualización pedida, o vacío si no hay ninguna. */
function updateText(n: MeshNode, online: boolean): string {
  const task = n.task;
  if (!task) return '';
  if (task.status === 'pending' && !online) return 'Se actualizará cuando vuelva a conectarse.';
  if (isUpdating(n)) return 'Actualizando…';
  if (task.status === 'failed') return `No se pudo actualizar.${n.version ? ` Sigue con la v${n.version}.` : ''}`;
  return task.detail === 'up_to_date' ? 'Ya tiene la última versión.' : `Actualizado a la v${n.version}.`;
}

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

/** Desde cuándo un nodo encendido no oye el sensor, o vacío si lo oye. */
function deafText(n: MeshNode): string {
  if (n.sensorAgeSeconds === undefined || hearsSensor(n)) return '';
  const since = (seconds: number) => formatShortDate(new Date(Date.now() - seconds * 1000).toISOString());
  if (bluetoothStopped(n)) {
    const fix = n.platform?.startsWith('esp32') ? 'La placa se reinicia sola para recuperarlo.' : 'El nodo lo reintenta solo; revisa que el Bluetooth esté encendido.';
    return `Bluetooth parado desde el ${since(n.bluetoothAgeSeconds!)}. ${fix}`;
  }
  if (n.sensorAgeSeconds === null) return 'Todavía no ha oído ningún sensor.';
  // Solo se culpa a la distancia si se sabe que el Bluetooth funciona
  if (n.bluetoothAgeSeconds !== undefined) return `Sensor lejos: no lo oye desde el ${since(n.sensorAgeSeconds)}.`;
  return `No oye el sensor desde el ${since(n.sensorAgeSeconds)}.`;
}

/** Genera un QR de un solo uso para vincular la app Android/iOS o un nodo Mesh sin teclear URLs ni secretos. */
export function PairDevicePanel({ source, onSecret }: { source: Source; onSecret: (secret: string) => void }) {
  const [devices, setDevices] = useState<PairedDevice[] | null>(null);
  const [meshNodes, setMeshNodes] = useState<MeshNode[]>([]);
  const [latestMeshVersion, setLatestMeshVersion] = useState<string | null>(null);
  const [locked, setLocked] = useState(false);
  const [secret, setSecret] = useState('');
  const [secretError, setSecretError] = useState('');
  const [error, setError] = useState('');
  const [role, setRole] = useState<'phone' | 'mesh'>('phone');
  const [phoneAdmin, setPhoneAdmin] = useState(false);
  const [label, setLabel] = useState('');
  const [room, setRoom] = useState('');
  const [busy, setBusy] = useState(false);
  const [pair, setPair] = useState<PairCodeResponse | null>(null);
  const [qrSvg, setQrSvg] = useState('');
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [copied, setCopied] = useState(false);
  const [copiedCmd, setCopiedCmd] = useState(false);
  const [meshOs, setMeshOs] = useState<MeshPlatform>('windows');
  const copyTimer = useRef(0);
  const cmdTimer = useRef(0);

  const loadDevices = useCallback(async () => {
    try {
      const [list, topo] = await Promise.all([
        listPairedDevices(source),
        getMeshTopology(source).catch(() => null),
      ]);
      setDevices(list.filter((d) => d.active));
      setMeshNodes(topo?.nodes ?? []);
      setLocked(false);
      setError('');
    } catch (e) {
      if (e instanceof UnauthorizedError) setLocked(true);
      else setError(message(e));
    }
  }, [source]);

  useEffect(() => {
    void loadDevices();
    return () => {
      window.clearTimeout(copyTimer.current);
      window.clearTimeout(cmdTimer.current);
    };
  }, [loadDevices]);

  // Refresca el estado en vivo de los nodos Mesh mientras esa pestaña está visible
  useEffect(() => {
    if (locked || role !== 'mesh') return;
    let alive = true;
    void fetchLatestMeshVersion().then((v) => alive && v && setLatestMeshVersion(v));
    const id = window.setInterval(() => {
      void getMeshTopology(source).then(
        (topo) => {
          setMeshNodes(topo.nodes);
        },
        () => undefined
      );
    }, 6000);
    return () => {
      alive = false;
      window.clearInterval(id);
    };
  }, [locked, role, source]);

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
      const nextSource = { ...source, apiSecret: secret.trim() };
      const [list, topo] = await Promise.all([
        listPairedDevices(nextSource),
        getMeshTopology(nextSource).catch(() => null),
      ]);
      setDevices(list.filter((d) => d.active));
      setMeshNodes(topo?.nodes ?? []);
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
        role: role === 'mesh' ? 'mesh' : phoneAdmin ? 'phone-admin' : 'phone',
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
    if (!activePair) return;
    window.clearTimeout(copyTimer.current);
    try {
      await navigator.clipboard.writeText(activePair.code);
      setCopied(true);
      copyTimer.current = window.setTimeout(() => setCopied(false), 2500);
    } catch {
      // Sin portapapeles HTTPS el código ya se muestra en texto grande
    }
  };

  const copyCmd = async () => {
    if (!activePair) return;
    window.clearTimeout(cmdTimer.current);
    try {
      await navigator.clipboard.writeText(meshInstallCommand(meshOs, activePair.serverUrl, activePair.code));
      setCopiedCmd(true);
      cmdTimer.current = window.setTimeout(() => setCopiedCmd(false), 2500);
    } catch {
      // Sin portapapeles HTTPS el comando sigue seleccionable en el bloque
    }
  };

  const activePair = pair && isMeshRole(pair.role) === (role === 'mesh') ? pair : null;
  const expired = Boolean(activePair && new Date(activePair.expiresAt).getTime() <= nowMs);
  const pairIsMesh = isMeshRole(activePair?.role);
  const phoneDevices = devices?.filter((d) => !isMeshRole(d.role)) ?? [];
  const meshDevices = devices?.filter((d) => isMeshRole(d.role)) ?? [];

  // Unifica nodos Mesh en vivo + tokens Mesh vinculados en una sola lista sin duplicados
  const matchedDeviceIds = new Set<string>();
  const norm = (s?: string) => (s ?? '').trim().toLowerCase();
  const unifiedMeshes: Array<{
    key: string;
    title: string;
    detail: string;
    status: MeshLedState;
    online: boolean;
    rssi?: number;
    nodeId?: string;
    deviceId?: string;
    canUpdate?: boolean;
    updateText?: string;
    updateLog?: string;
    notice?: string;
  }> = [];

  for (const n of meshNodes) {
    const match =
      meshDevices.find(
        (d) =>
          !matchedDeviceIds.has(d.deviceId) &&
          norm(d.label) === norm(n.name) &&
          norm(d.room) === norm(n.room)
      ) ??
      meshDevices.find(
        (d) =>
          !matchedDeviceIds.has(d.deviceId) &&
          (d.deviceId === n.nodeId || (norm(d.label) !== '' && norm(d.label) === norm(n.name)))
      );
    if (match) matchedDeviceIds.add(match.deviceId);
    const status = resolveMeshStatus(n);
    const online = status !== 'offline';
    const title = n.room || n.name || n.nodeId;
    unifiedMeshes.push({
      key: `node:${n.nodeId}`,
      title,
      detail: [
        n.name && n.name !== title ? n.name : '',
        n.platform,
        n.version ? `v${n.version}` : '',
        !online ? 'Apagado' : '',
      ]
        .filter(Boolean)
        .join(' · '),
      status,
      online,
      rssi: n.sensorAgeSeconds === undefined || hearsSensor(n) ? n.lastRssi : undefined,
      nodeId: n.nodeId,
      deviceId: match?.deviceId,
      canUpdate: online && needsUpdate(n, latestMeshVersion),
      updateText: updateText(n, online),
      updateLog: n.task?.status === 'failed' ? n.task.log : undefined,
      notice: status === 'deaf' || status === 'warning' ? deafText(n) : undefined,
    });
  }

  for (const d of meshDevices) {
    if (matchedDeviceIds.has(d.deviceId)) continue;
    const title = d.room || d.label || 'Nodo Mesh';
    unifiedMeshes.push({
      key: `dev:${d.deviceId}`,
      title,
      detail: [
        d.label && d.label !== title ? d.label : '',
        'Apagado',
        `Último uso: ${formatShortDate(d.lastUsedAt ?? d.createdAt)}`,
      ]
        .filter(Boolean)
        .join(' · '),
      status: 'offline',
      online: false,
      deviceId: d.deviceId,
    });
  }

  const order: Record<MeshLedState, number> = { sending: 0, online: 1, deaf: 2, warning: 3, offline: 4 };
  unifiedMeshes.sort((a, b) => {
    if (order[a.status] !== order[b.status]) return order[a.status] - order[b.status];
    return (b.rssi ?? -999) - (a.rssi ?? -999);
  });

  const meshCount = unifiedMeshes.length;

  const updateNode = async (nodeId: string) => {
    setError('');
    try {
      const next = await requestNodeUpdate(source, nodeId);
      setMeshNodes((prev) => prev.map((n) => (n.nodeId === nodeId ? { ...n, task: next.task } : n)));
    } catch (e) {
      if (e instanceof UnauthorizedError) setLocked(true);
      else setError(message(e));
    }
  };

  const removeUnifiedMesh = async (item: (typeof unifiedMeshes)[number]) => {
    setError('');
    try {
      if (item.nodeId) {
        await deleteMeshNode(source, item.nodeId);
        setMeshNodes((prev) => prev.filter((n) => n.nodeId !== item.nodeId));
      }
      if (item.deviceId) {
        await revokePairedDevice(source, item.deviceId);
        setDevices((prev) => prev?.filter((x) => x.deviceId !== item.deviceId) ?? null);
      }
    } catch (e) {
      if (e instanceof UnauthorizedError) setLocked(true);
      else setError(message(e));
    }
  };

  return (
    <section aria-labelledby="pair-title" className="mt-6">
      <h2 id="pair-title" className="font-display text-2xl font-semibold tracking-tight">
        Conectar teléfono o nodo
      </h2>
      <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        {locked
          ? 'Vincula teléfonos o nodos Mesh en un paso con un código de un solo uso que caduca en 5 minutos.'
          : role === 'phone'
            ? 'Escanea el QR desde la app Nivela en tu teléfono para conectarlo en un paso, sin escribir URLs ni claves. Caduca en 5 minutos y sirve una sola vez.'
            : 'Genera un código de un solo uso para instalar o vincular un nodo Mesh (PC, Raspberry Pi o Android) con su propio token revocable.'}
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
            <div className="flex flex-wrap gap-2" role="tablist" aria-label="Tipo de dispositivo">
              <button
                type="button"
                role="tab"
                aria-selected={role === 'phone'}
                onClick={() => setRole('phone')}
                className={`${role === 'phone' ? 'btn-primary' : 'btn-quiet'} flex items-center gap-2`}
              >
                <Smartphone aria-hidden="true" className="h-4 w-4 shrink-0" />
                Teléfono{devices !== null && phoneDevices.length > 0 ? ` (${phoneDevices.length})` : ''}
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={role === 'mesh'}
                onClick={() => setRole('mesh')}
                className={`${role === 'mesh' ? 'btn-primary' : 'btn-quiet'} flex items-center gap-2`}
              >
                <Wifi aria-hidden="true" className="h-4 w-4 shrink-0" />
                Nodo Mesh{devices !== null && meshCount > 0 ? ` (${meshCount})` : ''}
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

            {role === 'phone' && (
              <label
                className="flex cursor-pointer items-start gap-3 rounded-2xl px-4 py-3 text-[0.9375rem]"
                style={{ backgroundColor: 'var(--canvas)' }}
              >
                <input
                  type="checkbox"
                  checked={phoneAdmin}
                  onChange={(e) => setPhoneAdmin(e.target.checked)}
                  className="mt-1 h-4 w-4 shrink-0 accent-[var(--accent)]"
                />
                <span>
                  <span className="block font-semibold">Permisos de administrador</span>
                  <span className="block text-[0.875rem]" style={{ color: 'var(--muted)' }}>
                    Podrá agregar o quitar nodos Mesh sin escribir el secreto del servidor. Puedes revocar este teléfono aquí
                    cuando quieras.
                  </span>
                </span>
              </label>
            )}

            <button type="submit" className="btn-primary flex items-center gap-2" aria-disabled={busy}>
              <QrCode aria-hidden="true" className="h-5 w-5 shrink-0" />
              {busy ? 'Generando…' : activePair ? 'Generar nuevo QR' : 'Mostrar código QR'}
            </button>
          </form>

          {activePair && (
            <div className="mt-5 rounded-3xl p-5" style={{ backgroundColor: 'var(--canvas)' }}>
              <div className="flex flex-col items-center gap-4 sm:flex-row sm:items-start">
                <div
                  className="h-44 w-44 shrink-0 overflow-hidden rounded-2xl bg-white p-2 shadow-sm"
                  style={{ opacity: expired ? 0.35 : 1 }}
                  aria-label="Código QR de vinculación Nivela"
                  dangerouslySetInnerHTML={{ __html: qrSvg }}
                />
                <div className="w-full min-w-0 flex-1 text-center sm:text-left">
                  <p className="text-[0.875rem] font-semibold uppercase tracking-wider" style={{ color: 'var(--muted)' }}>
                    Código de un solo uso
                  </p>
                  <p className="mt-1 font-mono text-3xl font-bold tracking-[0.18em]">{activePair.code}</p>
                  <p className="mt-1 text-[0.9375rem]" style={{ color: expired ? 'var(--urgent)' : 'var(--muted)' }}>
                    {expired
                      ? 'Este código caducó. Genera uno nuevo.'
                      : `Caduca en ${formatCountdown(activePair.expiresAt, nowMs)}`}
                  </p>
                  <p
                    className={`mt-1 text-[0.875rem] ${pairIsMesh || isPhoneAdminRole(activePair.role) ? '' : 'truncate'}`}
                    style={{ color: 'var(--muted)' }}
                  >
                    {pairIsMesh
                      ? 'Escanea este QR en un teléfono Android viejo con la app Nivela Mesh, o usa el comando abajo en PC/Raspberry.'
                      : isPhoneAdminRole(activePair.role)
                        ? 'Teléfono con permisos de administrador (token propio revocable).'
                        : activePair.serverUrl}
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

              {pairIsMesh && !expired && (
                <div className="mt-4 border-t pt-4" style={{ borderColor: 'var(--border)' }}>
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <p className="flex items-center gap-2 text-[0.875rem] font-semibold">
                      <Terminal aria-hidden="true" className="h-4 w-4" />
                      Instalar nodo en PC / Raspberry (token exclusivo Mesh)
                    </p>
                    <div className="flex gap-1.5">
                      {(
                        [
                          ['windows', 'Windows'],
                          ['linux', 'Linux / Pi'],
                          ['macos', 'macOS'],
                        ] as const
                      ).map(([id, text]) => (
                        <button
                          key={id}
                          type="button"
                          onClick={() => {
                            setMeshOs(id);
                            setCopiedCmd(false);
                          }}
                          className={`${meshOs === id ? 'btn-primary' : 'btn-quiet'} !min-h-8 !px-3 !py-1 text-xs`}
                        >
                          {text}
                        </button>
                      ))}
                    </div>
                  </div>
                  <pre
                    className="mt-2.5 overflow-x-auto rounded-2xl p-3 font-mono text-xs leading-relaxed select-all"
                    style={{ backgroundColor: 'var(--surface)', color: 'var(--ink)' }}
                  >
                    {meshInstallCommand(meshOs, activePair.serverUrl, activePair.code)}
                  </pre>
                  <div className="mt-2.5 flex justify-end">
                    <button type="button" className="btn-quiet flex items-center gap-2" onClick={() => void copyCmd()}>
                      {copiedCmd ? <Check aria-hidden="true" className="h-4 w-4" /> : <Copy aria-hidden="true" className="h-4 w-4" />}
                      {copiedCmd ? 'Comando copiado' : 'Copiar comando'}
                    </button>
                  </div>
                </div>
              )}
            </div>
          )}

          {role === 'phone' ? (
            <div className="mt-5">
              <h3 className="text-[1.0625rem] font-semibold">Teléfonos vinculados</h3>
              {devices !== null && phoneDevices.length === 0 ? (
                <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                  Todavía no hay teléfonos vinculados.
                </p>
              ) : (
                phoneDevices.length > 0 && (
                  <ul className="mt-3 space-y-3">
                    {phoneDevices.map((d) => (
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
                )
              )}
            </div>
          ) : (
            <div className="mt-5">
              <h3 className="text-[1.0625rem] font-semibold">Meshes activas</h3>
              {devices !== null && unifiedMeshes.length === 0 ? (
                <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
                  Todavía no hay meshes activas.
                </p>
              ) : (
                unifiedMeshes.length > 0 && (
                  <ul className="mt-3 space-y-2.5">
                    {unifiedMeshes.map((m) => (
                      <li
                        key={m.key}
                        className="flex flex-wrap items-center justify-end gap-x-3 gap-y-2 rounded-3xl px-[18px] py-3"
                        style={{ backgroundColor: 'var(--canvas)' }}
                      >
                        <div className="flex min-w-[11rem] flex-1 items-center gap-3">
                          <MeshLed status={m.status} />
                          <div className="min-w-0 flex-1">
                            <div className="flex flex-wrap items-center gap-x-2.5 gap-y-0.5">
                              <p className="truncate text-[1rem] font-semibold">{m.title}</p>
                              <MeshWifiSignal online={m.online} rssi={m.rssi} warning={m.status === 'warning'} />
                            </div>
                            <p className="text-[0.875rem]" style={{ color: 'var(--muted)' }}>
                              {m.detail}
                            </p>
                            <p className="text-[0.875rem] font-semibold empty:hidden">{m.notice}</p>
                            <p role="status" className="text-[0.875rem] font-semibold empty:hidden">
                              {m.updateText}
                            </p>
                            {m.updateLog && (
                              <details className="mt-1 text-[0.875rem]">
                                <summary className="cursor-pointer py-1" style={{ color: 'var(--muted)' }}>
                                  Ver el motivo
                                </summary>
                                <pre className="mt-1 max-h-48 overflow-y-auto whitespace-pre-wrap font-mono text-[0.8125rem] [overflow-wrap:anywhere]">
                                  {m.updateLog}
                                </pre>
                              </details>
                            )}
                          </div>
                        </div>
                        {m.canUpdate && m.nodeId && (
                          <button
                            type="button"
                            className="btn-quiet !min-h-9 !px-3 flex items-center gap-1.5 text-sm"
                            aria-label={`Actualizar ${m.title}`}
                            onClick={() => void updateNode(m.nodeId!)}
                          >
                            <RefreshCw aria-hidden="true" className="h-4 w-4" />
                            Actualizar
                          </button>
                        )}
                        <button
                          type="button"
                          className="btn-quiet !min-h-9 !px-3 flex items-center gap-1.5 text-sm"
                          aria-label={`Quitar ${m.title}`}
                          onClick={() => void removeUnifiedMesh(m)}
                        >
                          <Trash2 aria-hidden="true" className="h-4 w-4" />
                          Quitar
                        </button>
                      </li>
                    ))}
                  </ul>
                )
              )}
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
        {device.label || (isMeshRole(device.role) ? 'Nodo Mesh' : 'Teléfono Nivela')}
      </p>
      <p className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        {[roleLabel(device.role), device.room, `Último uso: ${formatShortDate(device.lastUsedAt ?? device.createdAt)}`]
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
