import { Bluetooth } from '@phosphor-icons/react/dist/csr/Bluetooth';
import { ContactlessPayment } from '@phosphor-icons/react/dist/csr/ContactlessPayment';
import { DeviceMobileCamera } from '@phosphor-icons/react/dist/csr/DeviceMobileCamera';
import { MagnifyingGlass } from '@phosphor-icons/react/dist/csr/MagnifyingGlass';
import { motion, useReducedMotion } from 'motion/react';
import { useMemo, useState } from 'react';

type Method = 'Todos' | 'BLE automático' | 'NFC + BLE' | 'QR / Código';

interface SensorFamily {
  name: string;
  models: string;
  method: Exclude<Method, 'Todos'>;
  rustCore: string;
  notes: string;
}

const SENSORS: SensorFamily[] = [
  {
    name: 'AiDEX X / LinX / Lumi',
    models: 'AiDEX X, LinX, Ottai OEM compatibles',
    method: 'BLE automático',
    rustCore: 'core/src/drivers/aidex_x.rs',
    notes: 'Detección directa por Bluetooth desde la hoja «Emparejar sensor» sin necesidad de QR.',
  },
  {
    name: 'FreeStyle Libre 2 / 2+',
    models: 'Libre 2 EU, US 14-Day, Libre 2 Plus',
    method: 'NFC + BLE',
    rustCore: 'core/src/drivers/libre2.rs',
    notes: 'Activación y lectura inicial por NFC; streaming continuo minuto a minuto por Bluetooth.',
  },
  {
    name: 'FreeStyle Libre 3 / 3+ / Lingo',
    models: 'Libre 3, Libre 3 Plus, Lingo',
    method: 'NFC + BLE',
    rustCore: 'core/src/drivers/libre3.rs',
    notes: 'Emparejado inicial por NFC y actualizaciones en tiempo real por BLE.',
  },
  {
    name: 'Dexcom G7 / ONE+',
    models: 'Dexcom G7, Dexcom ONE+',
    method: 'QR / Código',
    rustCore: 'core/src/drivers/dexcom.rs',
    notes: 'Autenticación P-256 EC-JPAKE con el código de 4 dígitos o QR del aplicador.',
  },
  {
    name: 'Sibionics GS1 / GS2',
    models: 'Sibionics GS1, GS2',
    method: 'QR / Código',
    rustCore: 'core/src/drivers/sibionics.rs',
    notes: 'Escaneo de QR de la caja o del sensor con cifrado RC4 y recuperación de historial.',
  },
  {
    name: 'Sibionics GS3 (V3)',
    models: 'Sibionics GS3 V3',
    method: 'QR / Código',
    rustCore: 'core/src/drivers/sibionics3.rs',
    notes: 'Protocolo AES-128-OFB por paquete con sincronización de historial.',
  },
  {
    name: 'Accu-Chek SmartGuide',
    models: 'Accu-Chek SmartGuide',
    method: 'QR / Código',
    rustCore: 'core/src/drivers/accu_chek.rs',
    notes: 'Lecturas ShortFloat, códigos de estado y detección de valores < 40 mg/dL.',
  },
  {
    name: 'CareSens Air',
    models: 'CareSens Air',
    method: 'QR / Código',
    rustCore: 'core/src/drivers/caresens_air.rs',
    notes: 'Paquetes ADC de 30 muestras con compensación de temperatura.',
  },
  {
    name: 'Sinocare iCan',
    models: 'iCan i3, i6, i7',
    method: 'QR / Código',
    rustCore: 'core/src/drivers/ican.rs',
    notes: 'Driver abierto portado a Rust (AES-128-ECB/CBC-PKCS7 y notificaciones de 19 bytes).',
  },
  {
    name: 'Yuwell Anytime',
    models: 'Anytime CT2, CT3, CT4, CT5',
    method: 'BLE automático',
    rustCore: 'core/src/drivers/anytime.rs',
    notes: 'Driver abierto portado a Rust con registros crudos y computados.',
  },
  {
    name: 'Medtrum TouchCare Nano',
    models: 'TouchCare Nano, EasySense',
    method: 'BLE automático',
    rustCore: 'core/src/drivers/medtrum.rs',
    notes: 'Driver abierto en Rust con anuncios 0x4781 y paquetes CGM_DATA.',
  },
  {
    name: 'Ottai M8 / X1 (SyAi)',
    models: 'Ottai M8, X1, SyAi',
    method: 'BLE automático',
    rustCore: 'core/src/drivers/ottai.rs',
    notes: 'Framing BLE de 8/9 bytes con validación de señal y promedios.',
  },
  {
    name: 'Glutec MQ',
    models: 'RGMS-30, V3',
    method: 'BLE automático',
    rustCore: 'core/src/drivers/glutec_mq.rs',
    notes: 'Protocolo Nordic UART con verificación CRC16-Modbus.',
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
              <div>
                <div className="flex items-center justify-between gap-2">
                  <h3 className="font-display text-lg font-bold" style={{ margin: 0, color: 'var(--ink)' }}>
                    {sensor.name}
                  </h3>
                  <span
                    className="inline-flex shrink-0 items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-bold"
                    style={{ backgroundColor: 'var(--accent-soft)', color: 'var(--accent)' }}
                  >
                    <Icon size={14} weight="bold" />
                    {sensor.method}
                  </span>
                </div>
                <p className="mt-1 text-xs font-semibold" style={{ color: 'var(--muted)', margin: '0.25rem 0 0' }}>
                  {sensor.models}
                </p>
                <p className="mt-2.5 text-sm leading-relaxed" style={{ color: 'var(--muted)', margin: '0.6rem 0 0' }}>
                  {sensor.notes}
                </p>
              </div>
              <div className="border-t pt-2.5 text-xs font-mono" style={{ borderColor: 'var(--border)', color: 'var(--muted)' }}>
                Rust core: <code>{sensor.rustCore}</code>
              </div>
            </motion.div>
          );
        })}
      </div>
    </div>
  );
}
