import { useRef, useState, type CSSProperties, type ReactNode } from 'react';
import { Bell, ChevronDown, Minus, Play, Plus, Upload } from 'lucide-react';
import type { GlucoseUnit } from '../types';
import {
  ALARM_INFO,
  ALERT_ZONES,
  HIGH_REPEATS,
  highRepeat,
  limitRange,
  STALE_RANGE,
  STALE_REPEAT_MIN,
  withAlert,
  type AlertId,
  type AlertSettings,
  type AlertSound,
  type AlertZone,
  type TrendAlert,
  type ZoneAlert,
} from '../lib/alerts';
import { formatGlucose, getZoneLabel, MGDL_PER_MMOL } from '../lib/glucose';
import type { NotifyStatus } from '../lib/notify';
import { ALARMS, saveSoundFile } from '../lib/sound';
import type { Alerts } from '../lib/useAlerts';
import { Dialog } from './Dialog';

interface AlertsModalProps {
  alerts: Alerts;
  unit: GlucoseUnit;
  demo: boolean;
  onClose: () => void;
}

type RowId = AlertId | 'stale';

const PROBLEM: Partial<Record<NotifyStatus, string>> = {
  insecure:
    'Desde esta dirección el navegador no permite notificaciones: hace falta https. El sonido y el aviso dentro de la página sí funcionan.',
  unsupported:
    'Este navegador no ofrece notificaciones aquí. En iPhone, agrega Nivela a la pantalla de inicio y ábrela desde ahí. El sonido y el aviso dentro de la página sí funcionan.',
  denied:
    'Las notificaciones están bloqueadas. Puedes permitirlas en los ajustes del sitio, junto a la dirección. El sonido y el aviso dentro de la página sí funcionan.',
  default: 'Falta dar permiso para las notificaciones. El sonido y el aviso dentro de la página sí funcionan.',
};

const EVERY: Record<number, string> = { 30: '30 min', 60: 'hora', 90: '1 h 30', 120: '2 horas' };

export function AlertsModal({ alerts, unit, demo, onClose }: AlertsModalProps) {
  const ref = useRef<HTMLDialogElement | null>(null);
  const [open, setOpen] = useState<RowId | null>(null);
  const { settings, permission } = alerts;
  const problem = settings.on ? PROBLEM[permission] : undefined;
  const row = (id: RowId) => ({ open: open === id, onOpen: (next: boolean) => setOpen(next ? id : null) });

  return (
    <Dialog ref={ref} id="alerts-title" title="Alarmas" onClose={onClose}>
      {!settings.on ? (
        <>
          <p className="mt-3 text-base">Suenan cuando tu glucosa pasa un límite, hasta que las silencias. Para sonar, esta página tiene que estar abierta.</p>
          <button type="button" className="btn-primary mt-6" onClick={() => void alerts.enable()}>
            Activar alarmas
          </button>
          <p className="mt-4 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            Se guardan solo en este navegador.{permission === 'default' && ' Te pedirá permiso para mostrar notificaciones.'}
          </p>
        </>
      ) : (
        <>
          <Scale settings={settings} unit={unit} />
          {problem && (
            <div className="mt-4 rounded-3xl px-5 py-4 text-[0.9375rem]" style={{ backgroundColor: 'var(--surface-subtle)' }}>
              <p>{problem}</p>
              {permission === 'default' && (
                <button type="button" className="mt-1 min-h-11 font-semibold underline" onClick={() => void alerts.enable()}>
                  Dar permiso
                </button>
              )}
            </div>
          )}
          {alerts.soundFailed && (
            <p role="alert" className="mt-4 text-[0.9375rem] font-semibold">
              El navegador no dejó sonar. Permite el audio en los ajustes del sitio, junto a la dirección, y vuelve a
              escuchar.
            </p>
          )}
          {demo && (
            <p className="mt-4 text-[0.9375rem] font-semibold">
              Con datos de demostración no suenan solas. Usa «Probar alarma» para oírlas.
            </p>
          )}

          <h2 className="mt-6 mb-2 text-base font-semibold">Cuándo suena</h2>
          <ul className="rounded-3xl px-4 sm:px-[18px]" style={{ backgroundColor: 'var(--canvas)' }}>
            <ZoneRow zone="very-low" unit={unit} alerts={alerts} {...row('very-low')} />
            <ZoneRow zone="low" unit={unit} alerts={alerts} {...row('low')} />
            <TrendRow id="forecast" unit={unit} alerts={alerts} {...row('forecast')} />
            <ZoneRow zone="high" unit={unit} alerts={alerts} {...row('high')} />
            <ZoneRow zone="very-high" unit={unit} alerts={alerts} {...row('very-high')} />
            <TrendRow id="rate" unit={unit} alerts={alerts} {...row('rate')} />
            <StaleRow alerts={alerts} {...row('stale')} />
          </ul>

          <label className="mt-6 block text-base font-semibold">
            Volumen
            <input
              type="range"
              min={0.1}
              max={1}
              step={0.1}
              value={settings.volume}
              onChange={(e) => alerts.update({ ...settings, volume: Number(e.target.value) })}
              aria-valuetext={`${Math.round(settings.volume * 100)} %`}
              className="slider"
            />
          </label>

          {alerts.ringing ? (
            <button type="button" className="btn-primary mt-4 w-full" onClick={alerts.silence}>
              {alerts.silenceLabel}
            </button>
          ) : (
            <button type="button" className="btn-primary mt-4 w-full" onClick={() => alerts.test(open && open !== 'stale' ? open : 'very-low')}>
              Probar alarma
            </button>
          )}

          <div className="mt-5 space-y-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            <p>Estas alarmas se guardan solo en este navegador.</p>
            {permission === 'granted' && <ClosedPage alerts={alerts} />}
            <p>
              No sustituyen las alarmas de tu sensor: si se duerme el equipo o se corta la conexión, puede que no te enteres.
            </p>
          </div>
          <button type="button" className="mt-2 min-h-11 font-semibold underline" onClick={alerts.disable}>
            Desactivar alarmas
          </button>
        </>
      )}
    </Dialog>
  );
}

const isLow = (zone: AlertZone) => zone === 'very-low' || zone === 'low';

/** Dónde cae una glucosa en la barra. Escala logarítmica: 54 y 70 están tan separados como 180 y 250. */
const SCALE = { min: 40, max: 400 };
const at = (mgdl: number) => (Math.log(mgdl / SCALE.min) / Math.log(SCALE.max / SCALE.min)) * 100;

/** La barra de glucosa, con una campana donde empieza a sonar cada alarma encendida. */
function Scale({ settings, unit }: { settings: AlertSettings; unit: GlucoseUnit }) {
  const on = ALERT_ZONES.filter((z) => settings.zones[z].on).map((zone) => ({ zone, limit: settings.zones[zone].limit }));
  const spans = on.map(({ zone, limit }, i) =>
    isLow(zone) ? { zone, from: on[i - 1]?.limit ?? SCALE.min, to: limit } : { zone, from: limit, to: on[i + 1]?.limit ?? SCALE.max }
  );
  const apart = (zone: AlertZone) => {
    const pair: AlertZone[] = isLow(zone) ? ['very-low', 'low'] : ['high', 'very-high'];
    const [a, b] = pair.map((z) => settings.zones[z]);
    return a.on && b.on ? ({ '--side': zone === pair[0] ? -1 : 1, '--gap': at(b.limit) - at(a.limit) } as CSSProperties) : {};
  };
  const text = on.map(({ zone, limit }) => `${getZoneLabel(zone)}, ${formatGlucose(limit, unit)}`).join('. ');
  return (
    <div
      role="img"
      aria-label={text ? `Dónde empieza cada alarma. ${text}.` : 'Ninguna alarma suena por tu glucosa.'}
      className="alarm-scale"
    >
      <div className="alarm-bar">
        {spans.map(({ zone, from, to }) => (
          <i key={zone} style={{ left: `${at(from)}%`, width: `calc(${at(to) - at(from)}% - 2px)`, backgroundColor: `var(--${zone})` }} />
        ))}
      </div>
      {on.map(({ zone, limit }) => (
        <div key={zone} className="alarm-pin tnum" style={{ left: `${at(limit)}%`, color: `var(--${zone})`, ...apart(zone) }}>
          <b>{formatGlucose(limit, unit)}</b>
          <span>
            <Bell aria-hidden="true" className="h-4 w-4" strokeWidth={2.75} />
          </span>
        </div>
      ))}
    </div>
  );
}

interface RowProps {
  open: boolean;
  onOpen: (open: boolean) => void;
}

/** Una alarma: su nombre abre los detalles y el interruptor la enciende. Encenderla también los abre. */
function Row(p: RowProps & { name: string; note: string; color?: string; on: boolean; onSwitch: (on: boolean) => void; children: ReactNode }) {
  const open = p.open && p.on;
  return (
    <li className="alarm-row">
      <div className="flex items-center gap-3">
        <button
          type="button"
          aria-expanded={open}
          disabled={!p.on}
          onClick={() => p.onOpen(!open)}
          className="flex min-h-16 min-w-0 flex-1 items-center gap-3 rounded-xl py-2 text-left"
        >
          <span
            className="h-3.5 w-3.5 shrink-0 rounded-full"
            style={p.color ? { backgroundColor: p.color } : { border: '2px solid var(--muted)' }}
          />
          <span className="min-w-0 flex-1">
            <span className="block text-[1.0625rem] font-semibold">{p.name}</span>
            <span className="block text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
              {p.note}
            </span>
          </span>
          {p.on && <ChevronDown aria-hidden="true" className={`h-5 w-5 shrink-0 ${open ? 'rotate-180' : ''}`} style={{ color: 'var(--muted)' }} />}
        </button>
        <input
          type="checkbox"
          role="switch"
          checked={p.on}
          aria-label={p.name}
          onChange={(e) => {
            p.onSwitch(e.target.checked);
            p.onOpen(e.target.checked);
          }}
          className="switch"
        />
      </div>
      {open && <div className="pb-4">{p.children}</div>}
    </li>
  );
}

/** Un número grande con − y +, y debajo la barra para moverlo rápido. */
function Stepper(p: {
  label: string;
  value: number;
  text: string;
  suffix: string;
  range: { min: number; max: number };
  next: (direction: -1 | 1) => number;
  onChange: (value: number) => void;
}) {
  const { min, max } = p.range;
  const set = (v: number) => p.onChange(Math.min(max, Math.max(min, v)));
  return (
    <>
      <div className="flex items-center justify-center gap-1 sm:gap-4">
        <button type="button" className="round-button" aria-label={`Bajar ${p.label}`} disabled={p.value <= min} onClick={() => set(p.next(-1))}>
          <Minus aria-hidden="true" className="h-5 w-5" />
        </button>
        <p className="tnum min-w-32 text-center">
          <span className="font-display text-4xl font-bold">{p.text}</span>{' '}
          <span className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
            {p.suffix}
          </span>
        </p>
        <button type="button" className="round-button" aria-label={`Subir ${p.label}`} disabled={p.value >= max} onClick={() => set(p.next(1))}>
          <Plus aria-hidden="true" className="h-5 w-5" />
        </button>
      </div>
      <input
        type="range"
        min={min}
        max={max}
        value={p.value}
        aria-label={p.label}
        aria-valuetext={`${p.text} ${p.suffix}`}
        onChange={(e) => set(Number(e.target.value))}
        className="slider"
      />
    </>
  );
}

/** Los altos van de 5 en 5 mg/dL (0.5 mmol/L) y los bajos de 1 en 1 (0.1): ahí cada punto cuenta. */
function stepLimit(mgdl: number, direction: -1 | 1, zone: AlertZone, unit: GlucoseUnit): number {
  const fine = isLow(zone);
  if (unit === 'mg/dL') return fine ? mgdl + direction : (direction > 0 ? Math.floor(mgdl / 5) + 1 : Math.ceil(mgdl / 5) - 1) * 5;
  return Math.round((Math.round((mgdl / MGDL_PER_MMOL) * 10) / 10 + direction * (fine ? 0.1 : 0.5)) * MGDL_PER_MMOL);
}

function ZoneRow({ zone, unit, alerts, ...row }: RowProps & { zone: AlertZone; unit: GlucoseUnit; alerts: Alerts }) {
  const { settings } = alerts;
  const value = settings.zones[zone];
  const name = getZoneLabel(zone);
  const limit = formatGlucose(value.limit, unit);
  const every = highRepeat(settings);
  const set = (next: Partial<ZoneAlert>) => alerts.update(withAlert(settings, zone, next));

  return (
    <Row
      {...row}
      name={name}
      note={`En cuanto ${isLow(zone) ? 'bajas' : 'pasas'} de ${limit}${zone === 'high' ? ` y cada ${EVERY[every] ?? `${every} min`}` : ''}`}
      color={`var(--${zone})`}
      on={value.on}
      onSwitch={(on) => {
        if (!on && alerts.ringing?.kind === zone) alerts.hush();
        set({ on });
      }}
    >
      <Stepper
        label={`el límite de ${name.toLowerCase()}`}
        value={value.limit}
        text={limit}
        suffix={unit}
        range={limitRange(zone, settings.zones)}
        next={(direction) => stepLimit(value.limit, direction, zone, unit)}
        onChange={(mgdl) => set({ limit: mgdl })}
      />
      {zone === 'high' && (
        <fieldset className="mt-1 mb-4">
          <legend className="mb-2 text-[0.9375rem]">Si sigues alta, vuelve a sonar cada</legend>
          <div className="grid grid-cols-2 gap-2 min-[22rem]:grid-cols-4">
            {HIGH_REPEATS.map((minutes) => (
              <label key={minutes} className="alarm-choice">
                <input type="radio" name="high-repeat" className="sr-only" checked={every === minutes} onChange={() => set({ repeat: minutes })} />
                {minutes === 60 ? '1 hora' : EVERY[minutes]}
              </label>
            ))}
          </div>
        </fieldset>
      )}
      <SoundPicker id={zone} name={name} alerts={alerts} />
    </Row>
  );
}

/** Las que no tienen un límite propio: miran hacia dónde vas. */
function TrendRow({ id, unit, alerts, ...row }: RowProps & { id: TrendAlert; unit: GlucoseUnit; alerts: Alerts }) {
  const { settings } = alerts;
  const name = id === 'forecast' ? 'Baja en camino' : 'Cambio rápido';
  return (
    <Row
      {...row}
      name={name}
      note={
        id === 'forecast'
          ? `Si vas bajando y en media hora estarías por debajo de ${formatGlucose(settings.zones.low.limit, unit)}`
          : `Si sube o baja ${formatGlucose(3, unit)} ${unit} por minuto o más`
      }
      color={id === 'forecast' ? 'var(--low)' : undefined}
      on={settings.zones[id].on}
      onSwitch={(on) => {
        if (!on && alerts.ringing && ALARM_INFO[alerts.ringing.kind].id === id) alerts.hush();
        alerts.update(withAlert(settings, id, { on }));
      }}
    >
      <SoundPicker id={id} name={name} alerts={alerts} />
    </Row>
  );
}

/** Con qué suena una alarma: un tono incluido o un archivo propio. */
function SoundPicker({ id, name, alerts }: { id: AlertId; name: string; alerts: Alerts }) {
  const file = useRef<HTMLInputElement | null>(null);
  const [error, setError] = useState('');
  const value = alerts.settings.zones[id];
  const set = (next: Partial<AlertSound>) => alerts.update(withAlert(alerts.settings, id, next));

  const pick = async (picked: File | undefined) => {
    if (!picked) return;
    setError('');
    try {
      await saveSoundFile(id, picked);
      set({ tone: 'file', fileName: picked.name });
      alerts.listen(id, 'file');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'No se pudo usar ese archivo.');
    }
  };

  return (
    <>
      <div className="flex flex-wrap gap-2">
        <select
          value={value.tone}
          onChange={(e) => {
            const tone = e.target.value as AlertSound['tone'];
            set({ tone });
            alerts.listen(id, tone);
          }}
          aria-label={`Sonido para ${name.toLowerCase()}`}
          className="field mt-0! w-auto! flex-1 basis-36"
        >
          {ALARMS.map((t) => (
            <option key={t.id} value={t.id}>
              {t.name}
            </option>
          ))}
          {value.fileName && <option value="file">{value.fileName}</option>}
        </select>
        <button type="button" className="round-button" aria-label={`Escuchar el sonido de ${name.toLowerCase()}`} title="Escuchar" onClick={() => alerts.listen(id)}>
          <Play aria-hidden="true" className="h-5 w-5" />
        </button>
        <button
          type="button"
          className="flex min-h-12 items-center gap-2 rounded-full px-4 text-base font-semibold"
          style={{ backgroundColor: 'var(--surface-subtle)' }}
          aria-label={`Mi sonido: usar un archivo propio para ${name.toLowerCase()}`}
          onClick={() => file.current?.click()}
        >
          <Upload aria-hidden="true" className="h-5 w-5 shrink-0" />
          Mi sonido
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
      </div>
      {error && (
        <p role="alert" className="mt-2 text-[0.9375rem] font-semibold">
          {error}
        </p>
      )}
    </>
  );
}

/** Lo manda el servidor, así que solo funciona donde llegan las notificaciones con la página cerrada. */
function StaleRow({ alerts, ...row }: RowProps & { alerts: Alerts }) {
  const { settings, pushStatus } = alerts;
  const { stale } = settings;
  const set = (next: Partial<typeof stale>) => alerts.update({ ...settings, stale: { ...stale, ...next } });
  return (
    <Row {...row} name="Sensor sin señal" note={`Si pasan ${stale.minutes} min sin lecturas`} on={stale.on} onSwitch={(on) => set({ on })}>
      <Stepper
        label="los minutos sin lecturas"
        value={stale.minutes}
        text={String(stale.minutes)}
        suffix="min"
        range={STALE_RANGE}
        next={(direction) => stale.minutes + direction * 5}
        onChange={(minutes) => set({ minutes })}
      />
      <p className="text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        {pushStatus === 'on'
          ? `Llega como notificación, sin alarma, y se repite cada ${STALE_REPEAT_MIN} min.`
          : 'Aún no puede llegarte: depende de las notificaciones del servidor, y aquí no están activas.'}
      </p>
    </Row>
  );
}

/** Qué pasa al cerrar la página, y una prueba real que va y vuelve por el servidor. */
function ClosedPage({ alerts }: { alerts: Alerts }) {
  const [test, setTest] = useState<'idle' | 'sending' | 'sent' | 'failed'>('idle');
  const { pushStatus } = alerts;
  if (pushStatus === 'off') return null; // aún conectando
  if (pushStatus === 'failed') return <p>No se pudieron activar con la página cerrada. Se vuelve a intentar cada minuto.</p>;
  if (pushStatus !== 'on') return <p>Con la página cerrada no llega nada.</p>;
  return (
    <div>
      <p>Con la página cerrada te llega una notificación, con el sonido corto del sistema.</p>
      <button
        type="button"
        className="min-h-11 text-left font-semibold underline"
        style={{ color: 'var(--ink)' }}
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
    </div>
  );
}
