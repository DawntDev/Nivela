import { useState } from 'react';

type LedStatus = 'sending' | 'online' | 'warning' | 'offline';

interface DemoNode {
  room: string;
  device: string;
  platform: string;
  version: string;
  rssi: number | null;
  status: LedStatus;
  note?: string;
}

interface Scenario {
  id: string;
  label: string;
  reason: string;
  nodes: DemoNode[];
}

const SCENARIOS: Scenario[] = [
  {
    id: 'oficina',
    label: 'Oficina',
    reason: 'Los tres oyen el sensor, así que su punto verde parpadea. Oficina es el que mejor lo oye (−52 dBm, 3 arcos).',
    nodes: [
      { room: 'Oficina', device: 'Laptop Oficina', platform: 'windows-winrt', version: 'v0.2.2', rssi: -52, status: 'sending' },
      { room: 'Recámara', device: 'Raspberry Pi', platform: 'linux-aarch64', version: 'v0.2.2', rssi: -71, status: 'sending' },
      { room: 'Sala', device: 'Android Sala', platform: 'android', version: 'v0.2.2', rssi: -83, status: 'sending' },
    ],
  },
  {
    id: 'recamara',
    label: 'Recámara',
    reason: 'Caminas a la Recámara: ahora la Raspberry Pi lo oye más de 8 dB mejor (−49 dBm) y toma el relevo.',
    nodes: [
      { room: 'Recámara', device: 'Raspberry Pi', platform: 'linux-aarch64', version: 'v0.2.2', rssi: -49, status: 'sending' },
      { room: 'Sala', device: 'Android Sala', platform: 'android', version: 'v0.2.2', rssi: -72, status: 'sending' },
      { room: 'Oficina', device: 'Laptop Oficina', platform: 'windows-winrt', version: 'v0.2.2', rssi: -82, status: 'sending' },
    ],
  },
  {
    id: 'sala',
    label: 'Sala',
    reason: 'Bajas a la Sala: el Android antiguo pasa a ser el que mejor lo oye (−54 dBm) y se encienden sus 3 arcos.',
    nodes: [
      { room: 'Sala', device: 'Android Sala', platform: 'android', version: 'v0.2.2', rssi: -54, status: 'sending' },
      { room: 'Recámara', device: 'Raspberry Pi', platform: 'linux-aarch64', version: 'v0.2.2', rssi: -74, status: 'sending' },
      { room: 'Oficina', device: 'Laptop Oficina', platform: 'windows-winrt', version: 'v0.2.2', rssi: -86, status: 'sending' },
    ],
  },
  {
    id: 'estados',
    label: 'Sin señal / apagado',
    reason: 'Si un nodo deja de oír el sensor o de avisar al servidor, su punto pasa a amarillo; si se apaga, queda gris. Uno recién encendido queda en verde fijo hasta que lo oye.',
    nodes: [
      { room: 'Oficina', device: 'Laptop Oficina', platform: 'windows-winrt', version: 'v0.2.2', rssi: -56, status: 'sending' },
      { room: 'Recámara', device: 'Raspberry Pi', platform: 'linux-aarch64', version: 'v0.2.2', rssi: null, status: 'warning', note: 'No oye el sensor' },
      { room: 'Cocina', device: 'Mac mini', platform: 'macos-corebluetooth', version: 'v0.2.2', rssi: null, status: 'online', note: 'Recién encendido' },
      { room: 'Sala', device: 'Android Sala', platform: 'android', version: 'v0.2.2', rssi: null, status: 'offline', note: 'Apagado' },
    ],
  },
];

const STATUS_LABEL: Record<LedStatus, string> = {
  sending: 'Mandando datos',
  online: 'Activo',
  warning: 'Sin señal',
  offline: 'Apagado',
};

function signalLevel(status: LedStatus, rssi: number | null): 0 | 1 | 2 | 3 {
  if (status === 'offline' || rssi == null) return 0;
  if (rssi >= -60) return 3;
  if (rssi >= -75) return 2;
  return 1;
}

function WifiSignal({ status, rssi }: { status: LedStatus; rssi: number | null }) {
  const level = signalLevel(status, rssi);
  const activeColor = status === 'warning' || level === 1 ? 'var(--high)' : 'var(--in-range)';
  const offColor = 'var(--muted)';
  const arcStyle = (min: 1 | 2 | 3) => ({
    stroke: level >= min ? activeColor : offColor,
    opacity: level >= min ? 1 : 0.22,
    transition: 'opacity 240ms var(--ease-out), stroke 240ms ease',
  });

  return (
    <span className="inline-flex items-center gap-1.5 tnum">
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
            transition: 'opacity 240ms var(--ease-out), fill 240ms ease',
          }}
        />
      </svg>
      <span className="text-xs font-semibold" style={{ color: level > 0 ? 'var(--ink)' : 'var(--muted)' }}>
        {rssi != null ? `${rssi}\u00a0dBm` : 'Sin señal'}
      </span>
    </span>
  );
}

export function MeshFlowDiagram() {
  const [idx, setIdx] = useState(0);
  const scenario = SCENARIOS[idx];

  return (
    <div className="panel my-6 p-5 sm:p-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h3 className="font-display text-xl font-bold" style={{ margin: 0 }}>
            Prueba el relevo
          </h3>
          <p className="mt-1 text-sm" style={{ color: 'var(--muted)', margin: '0.2rem 0 0' }}>
            Cambia de habitación para ver cómo cambian el punto y la señal Wi-Fi en la web y la app.
          </p>
        </div>

        <div className="flex flex-wrap gap-1.5">
          {SCENARIOS.map((s, i) => (
            <button
              key={s.id}
              type="button"
              onClick={() => setIdx(i)}
              className="rounded-full px-3.5 py-1.5 text-xs font-bold transition-colors"
              style={{
                backgroundColor: idx === i ? 'var(--accent)' : 'var(--surface-subtle)',
                color: idx === i ? 'var(--on-accent)' : 'var(--ink)',
              }}
            >
              {s.label}
            </button>
          ))}
        </div>
      </div>

      <div className="mt-5">
        <ul className="flex flex-col gap-2.5 !list-none !p-0 !m-0 [&>li]:!mt-0">
          {scenario.nodes.map((node) => {
            const detail = [node.device, node.platform, node.version, node.note].filter(Boolean).join(' · ');
            return (
              <li
                key={node.room}
                className="flex flex-wrap items-center justify-between gap-x-4 gap-y-1.5 rounded-3xl px-[18px] py-3"
                style={{ backgroundColor: 'var(--canvas)' }}
              >
                <div className="flex min-w-[12rem] flex-1 items-center gap-3.5">
                  <span
                    role="img"
                    aria-label={STATUS_LABEL[node.status]}
                    title={STATUS_LABEL[node.status]}
                    className={`mesh-dot mesh-dot-${node.status}`}
                  />
                  <div className="min-w-0">
                    <p className="truncate text-[0.98rem] font-semibold leading-snug" style={{ margin: 0, color: 'var(--ink)' }}>
                      {node.room}
                    </p>
                    <p className="truncate text-xs sm:text-[0.84rem]" style={{ margin: 0, color: 'var(--muted)' }}>
                      {detail}
                    </p>
                  </div>
                </div>

                <div className="flex items-center gap-3">
                  <WifiSignal status={node.status} rssi={node.rssi} />
                </div>
              </li>
            );
          })}
        </ul>
      </div>

      <p className="mt-4 text-sm font-medium" style={{ margin: '1rem 0 0', color: 'var(--ink)' }}>
        {scenario.reason}
      </p>

      <div
        className="mt-3.5 flex flex-wrap items-center gap-x-5 gap-y-2 rounded-2xl px-4 py-2.5 text-xs font-semibold"
        style={{ backgroundColor: 'var(--surface-subtle)', color: 'var(--muted)' }}
      >
        <span className="inline-flex items-center gap-2">
          <span className="mesh-dot mesh-dot-sending" aria-hidden="true" />
          <span style={{ color: 'var(--ink)' }}>Mandando</span>
        </span>
        <span className="inline-flex items-center gap-2">
          <span className="mesh-dot mesh-dot-online" aria-hidden="true" />
          <span style={{ color: 'var(--ink)' }}>Activo</span>
        </span>
        <span className="inline-flex items-center gap-2">
          <span className="mesh-dot mesh-dot-warning" aria-hidden="true" />
          <span style={{ color: 'var(--ink)' }}>Sin señal</span>
        </span>
        <span className="inline-flex items-center gap-2">
          <span className="mesh-dot mesh-dot-offline" aria-hidden="true" />
          <span style={{ color: 'var(--ink)' }}>Apagado</span>
        </span>
      </div>
    </div>
  );
}
