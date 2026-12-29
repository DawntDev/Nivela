import { useRef, useState } from 'react';
import { MoonStar, Play, Upload } from 'lucide-react';
import type { GlucoseUnit } from '../types';
import {
  ALERT_ZONES,
  LIMIT_RANGE,
  REPEAT_MIN,
  RING_MIN,
  STALE_RANGE,
  STALE_REPEAT_MIN,
  type AlertZone,
  type ZoneAlert,
} from '../lib/alerts';
import { formatGlucose, getZoneLabel } from '../lib/glucose';
import type { NotifyStatus } from '../lib/notify';
import { ALARMS, saveSoundFile } from '../lib/sound';
import type { Alerts } from '../lib/useAlerts';
import { Dialog } from './Dialog';

interface AlertsModalProps {
  alerts: Alerts;
  unit: GlucoseUnit;
  demo: boolean;
  onClose: () => void;
  onBedside: () => void;
}

const PROBLEM: Partial<Record<NotifyStatus, string>> = {
  insecure:
    'Desde esta dirección el navegador no permite notificaciones: hace falta https. El sonido y el aviso dentro de la página sí funcionan.',
  unsupported:
    'Este navegador no ofrece notificaciones aquí. En iPhone, agrega Nivela a la pantalla de inicio y ábrela desde ahí. El sonido y el aviso dentro de la página sí funcionan.',
  denied:
    'Las notificaciones están bloqueadas. Puedes permitirlas en los ajustes del sitio, junto a la dirección. El sonido y el aviso dentro de la página sí funcionan.',
  default: 'Falta dar permiso para las notificaciones. El sonido y el aviso dentro de la página sí funcionan.',
};

export function AlertsModal({ alerts, unit, demo, onClose, onBedside }: AlertsModalProps) {
  const ref = useRef<HTMLDialogElement | null>(null);
  const { settings, permission } = alerts;
  const problem = settings.on ? PROBLEM[permission] : undefined;
  const bedside = (
    <div className="mt-5 flex flex-wrap items-center gap-x-5 gap-y-3 rounded-3xl px-5 py-4" style={{ backgroundColor: 'var(--surface-subtle)' }}>
      <p className="min-w-0 flex-1 basis-56 text-[0.9375rem]">
        <strong className="block text-[1.0625rem] font-semibold">Modo mesita</strong>
        Para dormir: tu glucosa en grande sobre una pantalla oscura que no se apaga.
      </p>
      <button
        type="button"
        className="btn-primary flex items-center gap-2"
        onClick={() => {
          onBedside(); // primero, mientras dura el gesto: la pantalla completa lo exige
          ref.current?.close();
        }}
      >
        <MoonStar aria-hidden="true" className="h-5 w-5 shrink-0" />
        Abrir
      </button>
    </div>
  );

  return (
    <Dialog ref={ref} id="alerts-title" title="Avisos" onClose={onClose}>
      <p className="mt-3 text-base" style={{ color: 'var(--muted)' }}>
        Una alarma que suena hasta que la detienes cuando tu glucosa pasa un límite. Para sonar necesita la página abierta,
        aunque estés en otra pestaña.
      </p>

      {!settings.on ? (
        <div className="mt-6">
          <button type="button" className="btn-primary" onClick={() => void alerts.enable()}>
            Activar avisos
          </button>
          {permission === 'default' && (
            <p className="mt-3 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
              El navegador te pedirá permiso. Solo se usa para avisarte de tu glucosa.
            </p>
          )}
          {bedside}
        </div>
      ) : (
        <>
          {problem && (
            <div className="mt-5 rounded-3xl px-5 py-4 text-[0.9375rem]" style={{ backgroundColor: 'var(--surface-subtle)' }}>
              <p>{problem}</p>
              {permission === 'default' && (
                <button type="button" className="mt-1 min-h-11 font-semibold underline" onClick={() => void alerts.enable()}>
                  Dar permiso
                </button>
              )}
            </div>
          )}
          {permission === 'granted' && <ClosedPage alerts={alerts} />}
          {bedside}
          {alerts.soundFailed && (
            <p role="alert" className="mt-5 text-[0.9375rem] font-semibold">
              El navegador no dejó sonar. Permite el audio en los ajustes del sitio, junto a la dirección, y vuelve a
              escuchar.
            </p>
          )}
          {demo && (
            <p className="mt-5 text-[0.9375rem] font-semibold">
              Con datos de demostración no se avisa solo. Usa «Probar» para ver cómo sería.
            </p>
          )}

          <ul className="mt-5 space-y-3">
            {ALERT_ZONES.map((zone) => (
              <ZoneRow key={zone} zone={zone} unit={unit} alerts={alerts} />
            ))}
            <StaleRow alerts={alerts} />
          </ul>

          <label className="mt-6 block text-[1.0625rem] font-semibold">
            Volumen de los avisos
            <input
              type="range"
              min={0.1}
              max={1}
              step={0.1}
              value={settings.volume}
              onChange={(e) => alerts.update({ ...settings, volume: Number(e.target.value) })}
              aria-valuetext={`${Math.round(settings.volume * 100)} %`}
              className="mt-1 block h-11 w-full"
              style={{ accentColor: 'var(--accent)' }}
            />
          </label>

          <p className="mt-4 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            Suena hasta que la detengas, {RING_MIN} min como máximo. Si sigues igual, vuelve a sonar: muy baja a los{' '}
            {REPEAT_MIN['very-low']} min y muy alta a los {REPEAT_MIN['very-high']}.
          </p>
          <p className="mt-3 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            El volumen final lo pone tu equipo: súbelo antes de dormir y pulsa «Probar».
          </p>
          <p className="mt-3 text-[0.9375rem] font-semibold">
            No sustituye las alarmas de tu sensor: si se duerme el equipo o se corta la conexión, puede que no te enteres.
          </p>

          <div className="mt-6 flex flex-wrap gap-3">
            {alerts.ringing && (
              <button type="button" className="btn-primary" onClick={alerts.stop}>
                Detener sonido
              </button>
            )}
            <button type="button" className="btn-quiet" onClick={alerts.disable}>
              Desactivar avisos
            </button>
          </div>
        </>
      )}
    </Dialog>
  );
}

/** Qué pasa al cerrar la página, y una prueba real que va y vuelve por el servidor. */
function ClosedPage({ alerts }: { alerts: Alerts }) {
  const [test, setTest] = useState<'idle' | 'sending' | 'sent' | 'failed'>('idle');
  const { pushStatus } = alerts;
  if (pushStatus === 'off') return null; // aún conectando
  return (
    <div className="mt-5 rounded-3xl px-5 py-4 text-[0.9375rem]" style={{ backgroundColor: 'var(--surface-subtle)' }}>
      {pushStatus === 'on' ? (
        <>
          <p>
            <strong className="font-semibold">Con la página cerrada</strong> también te avisa: llega una notificación con el
            sonido corto del sistema.
          </p>
          <button
            type="button"
            className="mt-1 min-h-11 text-left font-semibold underline"
            disabled={test === 'sending'}
            onClick={async () => {
              setTest('sending');
              setTest((await alerts.testPush()) ? 'sent' : 'failed');
            }}
          >
            {test === 'sending' ? 'Enviando…' : 'Enviar notificación de prueba'}
          </button>
          <p role="status">
            {test === 'sent' && 'Enviada. Debe aparecer en unos segundos.'}
            {test === 'failed' && 'El servidor no pudo enviarla. Inténtalo de nuevo en un momento.'}
          </p>
        </>
      ) : pushStatus === 'failed' ? (
        <p>No se pudieron activar los avisos con la página cerrada. Se vuelve a intentar cada minuto.</p>
      ) : (
        <p>Aquí solo te avisa con la página abierta. Con ella cerrada, no llega nada.</p>
      )}
    </div>
  );
}

/** Lo manda el servidor, así que solo funciona donde llegan las notificaciones con la página cerrada. */
function StaleRow({ alerts }: { alerts: Alerts }) {
  const { settings, pushStatus } = alerts;
  const { stale } = settings;
  const set = (next: Partial<typeof stale>) => alerts.update({ ...settings, stale: { ...stale, ...next } });
  return (
    <li className="rounded-3xl px-[18px] py-3.5" style={{ backgroundColor: 'var(--canvas)' }}>
      <label className="flex min-h-11 cursor-pointer items-center gap-3">
        <span className="h-3.5 w-3.5 shrink-0 rounded-full border-2" style={{ borderColor: 'var(--muted)' }} />
        <span className="min-w-0 flex-1 text-[1.0625rem] font-semibold">Sensor sin señal</span>
        <input
          type="checkbox"
          checked={stale.on}
          onChange={(e) => set({ on: e.target.checked })}
          className="h-6 w-6 shrink-0"
          style={{ accentColor: 'var(--accent)' }}
        />
      </label>
      {stale.on && (
        <div className="mt-2">
          <Limit
            id="stale-limit"
            label="Avisa si pasan"
            value={stale.minutes}
            range={STALE_RANGE}
            suffix="min sin lecturas"
            onChange={(minutes) => set({ minutes })}
          />
          <p className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            {pushStatus === 'on'
              ? `Llega como notificación normal, sin alarma, y se repite cada ${STALE_REPEAT_MIN} min.`
              : 'Aún no puede llegarte: depende de las notificaciones del servidor, y aquí no están activas.'}
          </p>
        </div>
      )}
    </li>
  );
}

/** Número con límites. Un valor a medio escribir (el «2» de 270) no entra en el rango y no se guarda. */
function Limit(p: {
  id: string;
  label: string;
  value: number;
  range: { min: number; max: number };
  suffix: string;
  onChange: (value: number) => void;
}) {
  const { min, max } = p.range;
  const [draft, setDraft] = useState(String(p.value));
  const valid = (text: string) => /^\d+$/.test(text) && Number(text) >= min && Number(text) <= max;
  const invalid = !valid(draft);
  return (
    <label className="mb-1 flex w-full flex-wrap items-center gap-x-2 gap-y-1 text-base sm:gap-x-3">
      {p.label}
      <input
        type="number"
        inputMode="numeric"
        min={min}
        max={max}
        value={draft}
        aria-invalid={invalid}
        aria-describedby={invalid ? p.id : undefined}
        onChange={(e) => {
          setDraft(e.target.value);
          if (valid(e.target.value)) p.onChange(Number(e.target.value));
        }}
        onBlur={() => invalid && setDraft(String(p.value))}
        className="field tnum mt-0! w-[5rem]! px-[14px]! font-semibold sm:w-[6.5rem]!"
      />
      <span style={{ color: 'var(--muted)' }}>{p.suffix}</span>
      {invalid && (
        <span id={p.id} className="w-full text-[0.9375rem] font-semibold">
          Escribe un valor entre {min} y {max}.
        </span>
      )}
    </label>
  );
}

function ZoneRow({ zone, unit, alerts }: { zone: AlertZone; unit: GlucoseUnit; alerts: Alerts }) {
  const { settings } = alerts;
  const file = useRef<HTMLInputElement | null>(null);
  const [error, setError] = useState('');
  const value = settings.zones[zone];
  const name = getZoneLabel(zone);
  const set = (next: Partial<ZoneAlert>) =>
    alerts.update({ ...settings, zones: { ...settings.zones, [zone]: { ...value, ...next } } });

  const pick = async (picked: File | undefined) => {
    if (!picked) return;
    setError('');
    try {
      await saveSoundFile(zone, picked);
      set({ tone: 'file', fileName: picked.name });
      alerts.listen(zone, 'file');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'No se pudo usar ese archivo.');
    }
  };

  return (
    <li className="rounded-3xl px-[18px] py-3.5" style={{ backgroundColor: 'var(--canvas)' }}>
      <label className="flex min-h-11 cursor-pointer items-center gap-3">
        <span className="h-3.5 w-3.5 shrink-0 rounded-full" style={{ backgroundColor: `var(--${zone})` }} />
        <span className="min-w-0 flex-1">
          <span className="block text-[1.0625rem] font-semibold">{name}</span>
        </span>
        <input
          type="checkbox"
          checked={value.on}
          onChange={(e) => {
            if (!e.target.checked && alerts.ringing?.zone === zone) alerts.stop();
            set({ on: e.target.checked });
          }}
          aria-label={`Avisar cuando esté ${name.toLowerCase()}`}
          className="h-6 w-6 shrink-0"
          style={{ accentColor: 'var(--accent)' }}
        />
      </label>

      {value.on && (
        <div className="mt-2 flex flex-wrap items-center gap-2">
          <Limit
            id={`${zone}-limit`}
            label={zone === 'very-low' ? 'Suena si baja de' : 'Suena si pasa de'}
            value={value.limit}
            range={LIMIT_RANGE[zone]}
            suffix={`mg/dL${unit === 'mmol/L' ? `, ${formatGlucose(value.limit, unit)} mmol/L` : ''}`}
            onChange={(limit) => set({ limit })}
          />
          <select
            value={value.tone}
            onChange={(e) => {
              const tone = e.target.value as ZoneAlert['tone'];
              set({ tone });
              alerts.listen(zone, tone);
            }}
            aria-label={`Sonido para ${name.toLowerCase()}`}
            className="field mt-0! min-w-0 sm:w-auto! sm:flex-1"
          >
            {ALARMS.map((t) => (
              <option key={t.id} value={t.id}>
                {t.name}
              </option>
            ))}
            {value.fileName && <option value="file">{value.fileName}</option>}
          </select>
          <button type="button" className="round-button" aria-label={`Escuchar el sonido de ${name.toLowerCase()}`} title="Escuchar" onClick={() => alerts.listen(zone)}>
            <Play aria-hidden="true" className="h-5 w-5" />
          </button>
          <button
            type="button"
            className="flex min-h-12 max-w-full items-center gap-[8px] rounded-full px-[16px] text-left text-base font-semibold"
            style={{ backgroundColor: 'var(--surface-subtle)' }}
            aria-label={`Mi sonido: usar un archivo propio para ${name.toLowerCase()}`}
            onClick={() => file.current?.click()}
          >
            <Upload aria-hidden="true" className="h-5 w-5 shrink-0" />
            Mi sonido
          </button>
          <button type="button" className="min-h-12 rounded-full px-3 text-base font-semibold underline" aria-label={`Probar el aviso de ${name.toLowerCase()}`} onClick={() => alerts.test(zone)}>
            Probar
          </button>
          <input
            ref={file}
            type="file"
            accept="audio/*"
            hidden
            onChange={(e) => {
              void pick(e.target.files?.[0]);
              e.target.value = ''; // permite volver a elegir el mismo
            }}
          />
          {error && (
            <p role="alert" className="w-full text-[0.9375rem] font-semibold">
              {error}
            </p>
          )}
        </div>
      )}
    </li>
  );
}
