import { Bluetooth } from '@phosphor-icons/react/dist/csr/Bluetooth';
import { ContactlessPayment } from '@phosphor-icons/react/dist/csr/ContactlessPayment';
import { DeviceMobileCamera } from '@phosphor-icons/react/dist/csr/DeviceMobileCamera';
import { MagnifyingGlass } from '@phosphor-icons/react/dist/csr/MagnifyingGlass';
import { motion, useReducedMotion } from 'motion/react';
import { useMemo, useState } from 'react';
import { SensorArt, type SensorArtId } from './SensorArt';

type Method = 'Todos' | 'BLE automático' | 'NFC + BLE' | 'QR / Código';

interface SensorFamily {
  name: string;
  art: SensorArtId;
  models: string;
  method: Exclude<Method, 'Todos'>;
  notes: string;
  /** La app ya entiende el protocolo, pero todavía no se conecta (Support.Protocol en Sensors.kt). */
  soon?: boolean;
}

const SENSORS: SensorFamily[] = [
  {
    name: 'AiDEX X / LinX / Lumi',
    art: 'aidex',
    models: 'AiDEX X, LinX, Lumi, Smart',
    method: 'BLE automático',
    notes: 'Aparece solo al buscar por Bluetooth. No hace falta escanear nada.',
  },
  {
    name: 'FreeStyle Libre 2 / 2+',
    art: 'libre',
    models: 'Libre 2 EU, US 14-Day, Libre 2 Plus',
    method: 'NFC + BLE',
    notes: 'Acerca la parte trasera del teléfono al sensor. Después, las lecturas llegan solas por Bluetooth.',
  },
  {
    name: 'FreeStyle Libre 3 / 3+ / Lingo',
    art: 'libre',
    models: 'Libre 3, Libre 3 Plus, Lingo',
    method: 'NFC + BLE',
    notes: 'Acerca la parte trasera del teléfono al sensor. Después, las lecturas llegan solas por Bluetooth.',
  },
  {
    name: 'Dexcom G7 / ONE+',
    art: 'dexcom',
    models: 'Dexcom G7, Dexcom ONE+',
    method: 'QR / Código',
    notes: 'Con el código de 4 números o el QR del aplicador.',
  },
  {
    name: 'Sibionics GS1 / GS2',
    art: 'sibionics',
    models: 'Sibionics GS1, GS2',
    method: 'QR / Código',
    notes: 'Escanea el QR de la caja.',
  },
  {
    name: 'Sibionics GS3 (V3)',
    art: 'sibionics',
    models: 'Sibionics GS3 V3',
    method: 'QR / Código',
    notes: 'Escanea el QR de la caja.',
  },
  {
    name: 'Accu-Chek SmartGuide',
    art: 'accuchek',
    models: 'Accu-Chek SmartGuide',
    method: 'QR / Código',
    notes: 'Escanea el código de la caja.',
  },
  {
    name: 'CareSens Air',
    art: 'caresens',
    models: 'CareSens Air',
    method: 'QR / Código',
    notes: 'Escanea el código de la caja.',
  },
  {
    name: 'Sinocare iCan',
    art: 'ican',
    models: 'iCan i3, i6, i7',
    method: 'QR / Código',
    notes: 'Todavía no se conecta con Nivela.',
    soon: true,
  },
  {
    name: 'Yuwell Anytime',
    art: 'anytime',
    models: 'Anytime CT2, CT3, CT4, CT5',
    method: 'BLE automático',
    notes: 'Todavía no se conecta con Nivela.',
    soon: true,
  },
  {
    name: 'Medtrum TouchCare Nano',
    art: 'medtrum',
    models: 'TouchCare Nano, EasySense',
    method: 'BLE automático',
    notes: 'Todavía no se conecta con Nivela.',
    soon: true,
  },
  {
    name: 'Ottai M8 / X1 (SyAi)',
    art: 'ottai',
    models: 'Ottai M8, X1, SyAi',
    method: 'BLE automático',
    notes: 'Todavía no se conecta con Nivela.',
    soon: true,
  },
  {
    name: 'Glutec MQ',
    art: 'glutec',
    models: 'RGMS-30, V3',
    method: 'BLE automático',
    notes: 'Todavía no se conecta con Nivela.',
    soon: true,
  },
];

const FILTERS: Method[] = ['Todos', 'BLE automático', 'NFC + BLE', 'QR / Código'];

export function SensorExplorer() {
  const [filter, setFilter] = useState<Method>('Todos');
  const [query, setQuery] = useState('');
  const reduce = useReducedMotion();

  const items = useMemo(() => {
    const q = query.trim().toLowerCase();
    return SENSORS.filter((s) => {
      const okMethod = filter === 'Todos' || s.method === filter;
      const okQuery = !q || `${s.name} ${s.models} ${s.notes}`.toLowerCase().includes(q);
      return okMethod && okQuery;
    });
  }, [filter, query]);

  return (
    <div className="my-6">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div className="flex flex-wrap gap-2">
          {FILTERS.map((f) => {
            const active = filter === f;
            return (
              <button
                key={f}
                type="button"
                onClick={() => setFilter(f)}
                className="relative rounded-full px-4 py-2 text-sm font-semibold transition-colors"
                style={{
                  backgroundColor: active ? 'var(--accent)' : 'var(--surface)',
                  color: active ? 'var(--on-accent)' : 'var(--ink)',
                  border: '1px solid var(--border)',
                }}
              >
                {f}
              </button>
            );
          })}
        </div>

        <label className="relative block sm:w-64">
          <span className="sr-only">Filtrar sensor por nombre</span>
          <MagnifyingGlass
            size={17}
            weight="bold"
            className="pointer-events-none absolute left-3.5 top-1/2 -translate-y-1/2"
            style={{ color: 'var(--muted)' }}
          />
          <input
            type="search"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Filtrar (ej. Libre, AiDEX)..."
            className="w-full rounded-full border py-2 pl-10 pr-4 text-sm font-medium outline-none"
            style={{ backgroundColor: 'var(--surface)', borderColor: 'var(--border)', color: 'var(--ink)' }}
          />
        </label>
      </div>

      <div className="mt-5 grid grid-cols-1 gap-4 sm:grid-cols-2">
        {items.map((sensor) => {
          const Icon =
            sensor.method === 'BLE automático'
              ? Bluetooth
              : sensor.method === 'NFC + BLE'
                ? ContactlessPayment
                : DeviceMobileCamera;
          return (
            <motion.div
              key={sensor.name}
              layout={!reduce}
              initial={reduce ? false : { opacity: 0, y: 12 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ duration: 0.28, ease: [0.23, 1, 0.32, 1] }}
              className="panel flex flex-col justify-between gap-3 p-5"
            >
              <div className="flex items-start gap-4">
                <SensorArt id={sensor.art} className="h-20 w-20 shrink-0" />
                <div className="min-w-0">
                  <h3 className="font-display text-lg font-bold leading-snug" style={{ margin: 0, color: 'var(--ink)' }}>
                    {sensor.name}
                  </h3>
                  <p className="text-sm" style={{ color: 'var(--muted)', margin: '0.2rem 0 0' }}>
                    {sensor.models}
                  </p>
                  <p className="text-[0.9375rem] leading-relaxed" style={{ color: 'var(--ink)', margin: '0.6rem 0 0' }}>
                    {sensor.notes}
                  </p>
                </div>
              </div>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <p className="text-sm font-bold" style={{ margin: 0, color: sensor.soon ? 'color-mix(in oklab, var(--high) 80%, var(--ink))' : 'var(--in-range)' }}>
                  {sensor.soon ? '○ En preparación' : '● Se conecta hoy'}
                </p>
                {!sensor.soon && (
                  <span
                    className="inline-flex shrink-0 items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-bold"
                    style={{ backgroundColor: 'var(--accent-soft)', color: 'var(--accent)' }}
                  >
                    <Icon size={14} weight="bold" />
                    {sensor.method}
                  </span>
                )}
              </div>
            </motion.div>
          );
        })}
      </div>
    </div>
  );
}
