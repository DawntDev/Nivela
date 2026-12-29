import { ArrowRight, Moon, Printer, SlidersHorizontal, Sun } from 'lucide-react';
import type { ReactNode } from 'react';
import type { GlucosePoint, GlucoseUnit } from '../types';
import {
  formatAge,
  formatDelta,
  getGlucoseZone,
  getTrendMeta,
  getZoneLabel,
} from '../lib/glucose';
import { Logo } from './Logo';
import { Count } from './Count';

/** Sin lectura en este tiempo, el número ya no se presenta como actual. */
const STALE_MS = 15 * 60_000;

interface HeroProps {
  latest: GlucosePoint | null;
  now: number;
  unit: GlucoseUnit;
  low: number;
  high: number;
  dark: boolean;
  status: string;
  onUnit: (u: GlucoseUnit) => void;
  onToggleTheme: () => void;
  onOpenSettings: () => void;
  /** La gráfica principal. */
  children: ReactNode;
}

export function Hero(p: HeroProps) {
  const { latest, unit } = p;
  const stale = !latest || p.now - latest.timestamp > STALE_MS;
  const zone = latest ? getGlucoseZone(latest.mgdl, p.low, p.high) : 'in-range';
  const state = stale ? 'stale' : zone.includes('high') ? 'high' : zone.includes('low') ? 'low' : 'ok';
  const trend = getTrendMeta(latest?.direction ?? 'NONE');
  const double = latest?.direction === 'DoubleUp' || latest?.direction === 'DoubleDown';

  const headline = !latest
    ? 'Esperando la primera lectura'
    : stale
      ? `Sin lecturas nuevas. La última fue ${formatAge(latest.timestamp, p.now)}`
      : `${getZoneLabel(zone)}, ${trend.label.toLowerCase()}`;

  return (
    <header className="hero pb-6 sm:pb-9" data-state={state}>
      <div className="gutter mx-auto max-w-6xl 2xl:max-w-7xl">
        <div className="safe-top flex flex-wrap items-center justify-between gap-3">
          <Logo className="h-9 w-auto sm:h-11" />
          <div className="no-print flex items-center gap-1 sm:gap-2">
            <button
              type="button"
              onClick={() => p.onUnit(unit === 'mg/dL' ? 'mmol/L' : 'mg/dL')}
              className="min-h-11 rounded-full px-3 text-[0.9375rem] font-semibold hover:bg-(--hero-tint) sm:px-4"
              aria-label={`Unidad: ${unit}. Cambiar a ${unit === 'mg/dL' ? 'mmol/L' : 'mg/dL'}`}
            >
              {unit}
            </button>
            <IconButton label="Imprimir informe" onClick={() => window.print()} className="hidden sm:flex">
              <Printer className="h-5 w-5" />
            </IconButton>
            <IconButton label={p.dark ? 'Usar tema claro' : 'Usar tema oscuro'} onClick={p.onToggleTheme}>
              {p.dark ? <Sun className="h-5 w-5" /> : <Moon className="h-5 w-5" />}
            </IconButton>
            <IconButton label="Conexión y rango" onClick={p.onOpenSettings}>
              <SlidersHorizontal className="h-5 w-5" />
            </IconButton>
          </div>
        </div>

        <div className="mt-10 flex flex-wrap items-end justify-between gap-x-10 gap-y-5 sm:mt-16 [@media(max-height:480px)]:mt-6">
          {latest && (
          <div className="flex flex-wrap items-end gap-3 sm:gap-6">
            <span
              className="font-display reading font-bold leading-[0.76] tracking-[-0.045em]"
              style={{ opacity: stale ? 0.6 : 1 }}
            >
              <Count mgdl={latest.mgdl} unit={unit} />
            </span>
            <div className="flex flex-col gap-2 pb-0.5">
              {!stale && trend.symbol !== '·' && (
                <TrendArrow angle={trend.angleDeg} double={double} label={trend.label} />
              )}
              <span className="text-lg font-semibold sm:text-xl">{unit}</span>
            </div>
          </div>
          )}
          <div className="min-w-0 pb-0.5">
            {/* Solo se anuncia un cambio de estado, no cada lectura ni cada minuto que pasa */}
            <p className="sr-only" role="status">
              {!latest ? '' : stale ? 'Sin lecturas nuevas' : `Glucosa ${getZoneLabel(zone).toLowerCase()}, ${trend.label.toLowerCase()}`}
            </p>
            <h1 key={state + trend.label} className="swap font-display max-w-md text-[min(1.875rem,13vw)] font-semibold leading-tight tracking-tight text-balance sm:text-4xl">
              {headline}
            </h1>
            <p className="mt-2 text-[1.0625rem]" style={{ color: 'var(--hero-soft)' }}>
              {latest && !stale
                ? `${formatDelta(latest.deltaMgdl, unit)}, ${formatAge(latest.timestamp, p.now)}. `
                : ''}
              {p.status}
            </p>
          </div>
        </div>
        {p.children}
      </div>
    </header>
  );
}

function IconButton(props: { label: string; onClick: () => void; className?: string; children: ReactNode }) {
  return (
    <button
      type="button"
      onClick={props.onClick}
      aria-label={props.label}
      title={props.label}
      className={`size-[min(2.75rem,16vw)] items-center justify-center rounded-full hover:bg-(--hero-tint) ${props.className ?? 'flex'}`}
    >
      {props.children}
    </button>
  );
}

/** Gira como una aguja con resorte; en los cambios rápidos la segunda flecha sale de la primera. */
function TrendArrow(p: { angle: number; double: boolean; label: string }) {
  const size = 'h-10 w-10 sm:h-16 sm:w-16';
  const arrow = (
    <ArrowRight
      aria-hidden="true"
      className={`turn ${size}`}
      strokeWidth={3}
      style={{ transform: `rotate(${p.angle}deg)` }}
    />
  );
  return (
    <span
      className={`pop relative flex ${p.double ? 'w-[4.1rem] sm:w-[7.1rem]' : size}`}
      role="img"
      aria-label={p.label}
    >
      {arrow}
      <span className={`second-arrow absolute left-0 top-0 ${p.double ? 'is-out' : ''}`}>{arrow}</span>
    </span>
  );
}
