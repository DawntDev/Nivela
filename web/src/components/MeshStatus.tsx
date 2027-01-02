import type { MeshNode } from '../lib/nivela';

export type MeshLedState = 'sending' | 'online' | 'deaf' | 'warning' | 'offline';

/** El sensor se anuncia cada minuto: pasados tres sin oírlo, el nodo está encendido pero no aporta lecturas. */
const HEARD_SECONDS = 180;

export const hearsSensor = (node: MeshNode) => node.sensorAgeSeconds != null && node.sensorAgeSeconds <= HEARD_SECONDS;

/** Con aparatos Bluetooth alrededor, dos minutos sin oír ninguno es que la escucha se paró. */
const BLUETOOTH_SECONDS = 120;

export const bluetoothStopped = (node: MeshNode) => (node.bluetoothAgeSeconds ?? 0) > BLUETOOTH_SECONDS;

/** Recién encendido todavía no ha tenido tiempo de oír el sensor: no es un problema. */
const justStarted = (node: MeshNode) => (node.uptimeSecs ?? 0) > 0 && node.uptimeSecs! <= HEARD_SECONDS;

/** Gris: apagado. Verde que parpadea: oye el sensor y manda datos. Verde fijo: encendido. Amarillo: no llega señal. */
export function resolveMeshStatus(node: MeshNode): MeshLedState {
  const ageSec = node.ageSeconds ?? Math.max(0, (Date.now() - node.lastSeenMs) / 1000);
  const online = node.online ?? ageSec < 120;
  if (!online) return 'offline';
  if (ageSec > 45) return 'warning';
  if (hearsSensor(node)) return 'sending';
  return node.sensorAgeSeconds === undefined || (justStarted(node) && !bluetoothStopped(node)) ? 'online' : 'deaf';
}

export function meshStatusLabel(status: MeshLedState): string {
  switch (status) {
    case 'sending':
      return 'Mandando datos';
    case 'online':
      return 'Activo';
    case 'deaf':
      return 'No oye el sensor';
    case 'warning':
      return 'Con problema';
    case 'offline':
      return 'Apagado';
  }
}

export function signalLevel(online: boolean, rssi?: number): 0 | 1 | 2 | 3 {
  if (!online || rssi == null) return 0;
  if (rssi >= -60) return 3;
  if (rssi >= -75) return 2;
  return 1;
}

export function MeshLed({ status }: { status: MeshLedState }) {
  const label = meshStatusLabel(status);
  return (
    <span
      role="img"
      aria-label={label}
      title={label}
      className={`mesh-dot mesh-dot-${status}`}
    />
  );
}

/** Icono Wi-Fi de 3 arcos que refleja la intensidad RSSI en tiempo real. */
export function MeshWifiSignal({
  online,
  rssi,
  warning = false,
  className = '',
}: {
  online: boolean;
  rssi?: number;
  warning?: boolean;
  className?: string;
}) {
  const level = signalLevel(online, rssi);
  const activeColor = warning || level === 1 ? 'var(--high)' : 'var(--in-range)';
  const offColor = 'var(--muted)';
  const arcStyle = (minLevel: 1 | 2 | 3) => ({
    stroke: level >= minLevel ? activeColor : offColor,
    opacity: level >= minLevel ? 1 : 0.22,
    transition: 'opacity 220ms var(--ease-out), stroke 220ms ease',
  });

  return (
    <span
      className={`inline-flex items-center gap-1.5 tabular-nums ${className}`}
      title={online && rssi != null ? `Señal ${rssi} dBm` : online ? 'Sin sensor cerca' : 'Apagado'}
    >
      <svg
        viewBox="0 0 24 24"
        fill="none"
        strokeWidth="2.2"
        strokeLinecap="round"
        strokeLinejoin="round"
        aria-hidden="true"
        className="h-4 w-4 shrink-0"
      >
        <path d="M2.5 9.5a13.4 13.4 0 0 1 19 0" style={arcStyle(3)} />
        <path d="M5.5 12.5a9.2 9.2 0 0 1 13 0" style={arcStyle(2)} />
        <path d="M8.5 15.5a5 5 0 0 1 7 0" style={arcStyle(1)} />
        <circle
          cx="12"
          cy="19"
          r="1.35"
          stroke="none"
          style={{
            fill: level > 0 ? activeColor : offColor,
            opacity: level > 0 ? 1 : 0.35,
            transition: 'opacity 220ms var(--ease-out), fill 220ms ease',
          }}
        />
      </svg>
      {online && rssi != null && (
        <span className="text-[0.8125rem] font-semibold" style={{ color: 'var(--muted)' }}>
          {rssi}&nbsp;dBm
        </span>
      )}
    </span>
  );
}
