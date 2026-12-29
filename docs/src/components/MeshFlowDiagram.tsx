import { Broadcast } from '@phosphor-icons/react/dist/csr/Broadcast';
import { Cpu } from '@phosphor-icons/react/dist/csr/Cpu';
import { DesktopTower } from '@phosphor-icons/react/dist/csr/DesktopTower';
import { DeviceMobile } from '@phosphor-icons/react/dist/csr/DeviceMobile';
import { Laptop } from '@phosphor-icons/react/dist/csr/Laptop';
import { motion, useReducedMotion } from 'motion/react';
import { useState } from 'react';

const ROOMS = [
  {
    id: 'oficina',
    label: 'Estás en la Oficina',
    leader: 'Laptop Oficina',
    nodes: [
      { name: 'Laptop Oficina', platform: 'Linux / Windows', rssi: -52, leader: true, icon: Laptop },
      { name: 'Raspberry Pi Recámara', platform: 'Linux ARM64', rssi: -79, leader: false, icon: Cpu },
      { name: 'Android Sala', platform: 'Servicio Android', rssi: -84, leader: false, icon: DeviceMobile },
    ],
    reason: 'Señal -52 dBm (+27 dB por encima del segundo nodo). Toma el lease exclusivo de 45 s.',
  },
  {
    id: 'recamara',
    label: 'Caminas a la Recámara',
    leader: 'Raspberry Pi Recámara',
    nodes: [
      { name: 'Laptop Oficina', platform: 'Linux / Windows', rssi: -81, leader: false, icon: Laptop },
      { name: 'Raspberry Pi Recámara', platform: 'Linux ARM64', rssi: -49, leader: true, icon: Cpu },
      { name: 'Android Sala', platform: 'Servicio Android', rssi: -74, leader: false, icon: DeviceMobile },
    ],
    reason: 'Supera la histéresis de +8 dB tras el dwell de 45 s: el coordinador cede el relevo sin perder lecturas.',
  },
  {
    id: 'sala',
    label: 'Bajas a la Sala',
    leader: 'Android Sala',
    nodes: [
      { name: 'Laptop Oficina', platform: 'Linux / Windows', rssi: -88, leader: false, icon: Laptop },
      { name: 'Raspberry Pi Recámara', platform: 'Linux ARM64', rssi: -76, leader: false, icon: Cpu },
      { name: 'Android Sala', platform: 'Servicio Android', rssi: -54, leader: true, icon: DeviceMobile },
    ],
    reason: 'Android Sala pasa a líder; los otros dos nodos quedan en escucha pasiva sin competir por GATT.',
  },
] as const;

export function MeshFlowDiagram() {
  const [roomIdx, setRoomIdx] = useState(0);
  const reduce = useReducedMotion();
  const room = ROOMS[roomIdx];

  return (
    <div className="panel my-6 p-5 sm:p-7">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h3 className="font-display text-xl font-bold" style={{ margin: 0 }}>
            Simulador de relevo automático (Leader Handoff)
          </h3>
          <p className="mt-1 text-sm" style={{ color: 'var(--muted)', margin: '0.25rem 0 0' }}>
            Elige en qué habitación estás para ver cómo el servidor coordina qué nodo escucha mejor tu sensor.
          </p>
        </div>

        <div className="flex flex-wrap gap-2">
          {ROOMS.map((r, i) => (
            <button
              key={r.id}
              type="button"
              onClick={() => setRoomIdx(i)}
              className="rounded-full px-3.5 py-2 text-xs font-bold transition-colors"
              style={{
                backgroundColor: roomIdx === i ? 'var(--accent)' : 'var(--surface-subtle)',
                color: roomIdx === i ? 'var(--on-accent)' : 'var(--ink)',
              }}
            >
              {r.label}
            </button>
          ))}
        </div>
      </div>

      <div className="mt-6 grid grid-cols-1 gap-4 md:grid-cols-3">
        {room.nodes.map((node) => {
          const Icon = node.icon;
          const pct = Math.min(100, Math.max(15, (100 + node.rssi) * 1.8));
          return (
            <motion.div
              key={node.name}
              layout={!reduce}
              className="rounded-2xl border p-4 transition-colors"
              style={{
                backgroundColor: node.leader ? 'var(--accent-soft)' : 'var(--canvas)',
                borderColor: node.leader ? 'var(--accent)' : 'var(--border)',
              }}
            >
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2.5">
                  <span
                    className="flex h-9 w-9 items-center justify-center rounded-xl"
                    style={{
                      backgroundColor: node.leader ? 'var(--accent)' : 'var(--surface-subtle)',
                      color: node.leader ? 'var(--on-accent)' : 'var(--ink)',
                    }}
                  >
                    <Icon size={20} weight="bold" />
                  </span>
                  <div>
                    <div className="font-display text-sm font-bold">{node.name}</div>
                    <div className="text-xs" style={{ color: 'var(--muted)' }}>
                      {node.platform}
                    </div>
                  </div>
                </div>
                <span
                  className="rounded-full px-2.5 py-0.5 text-[11px] font-bold"
                  style={{
                    backgroundColor: node.leader ? 'var(--in-range)' : 'var(--surface-subtle)',
                    color: node.leader ? '#ffffff' : 'var(--muted)',
                  }}
                >
                  {node.leader ? 'Líder' : 'Pasivo'}
                </span>
              </div>

              <div className="mt-4">
                <div className="flex justify-between text-xs font-semibold">
                  <span style={{ color: 'var(--muted)' }}>Señal BLE (EMA)</span>
                  <span className="tnum">{node.rssi} dBm</span>
                </div>
                <div className="mt-1.5 h-2 overflow-hidden rounded-full" style={{ backgroundColor: 'var(--surface-subtle)' }}>
                  <motion.div
                    initial={false}
                    animate={{ width: `${pct}%` }}
                    transition={{ duration: 0.4, ease: [0.23, 1, 0.32, 1] }}
                    className="h-full rounded-full"
                    style={{ backgroundColor: node.leader ? 'var(--in-range)' : 'var(--muted)' }}
                  />
                </div>
              </div>
            </motion.div>
          );
        })}
      </div>

      <div
        className="mt-4 flex flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3 text-sm"
        style={{ backgroundColor: 'var(--surface-subtle)' }}
      >
        <div className="flex items-center gap-2 font-semibold">
          <Broadcast size={18} weight="bold" style={{ color: 'var(--accent)' }} />
          <span>{room.reason}</span>
        </div>
        <div className="flex items-center gap-1.5 text-xs font-bold" style={{ color: 'var(--muted)' }}>
          <DesktopTower size={16} weight="bold" />
          <span>Deduplicado en SQLite (bucket 15 s)</span>
        </div>
      </div>
    </div>
  );
}
