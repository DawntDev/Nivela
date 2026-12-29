import { useMemo, useRef, useState } from 'react';
import type { GlucosePoint, GlucoseUnit, TreatmentEvent } from '../types';
import {
  formatGlucose,
  getGlucoseZone,
  getZoneColorVar,
  getZoneLabel,
} from '../lib/glucose';

interface GlucoseChartProps {
  points: GlucosePoint[];
  treatments: TreatmentEvent[];
  unit: GlucoseUnit;
  windowHours: number;
  lowLimit: number;
  highLimit: number;
}

const CHART_W = 960;
const CHART_H = 340;
const PAD = { top: 18, right: 20, bottom: 38, left: 52 };

export function GlucoseChart({
  points,
  treatments,
  unit,
  windowHours,
  lowLimit,
  highLimit,
}: GlucoseChartProps) {
  const svgRef = useRef<SVGSVGElement | null>(null);
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);

  const nowMs = points.length > 0 ? Math.max(Date.now(), points[points.length - 1].timestamp) : Date.now();
  const minTime = nowMs - windowHours * 3600 * 1000;
  const maxTime = nowMs;

  const visiblePoints = useMemo(
    () => points.filter((p) => p.timestamp >= minTime && p.timestamp <= maxTime),
    [points, minTime, maxTime]
  );

  const visibleTreatments = useMemo(
    () => treatments.filter((t) => t.timestamp >= minTime && t.timestamp <= maxTime),
    [treatments, minTime, maxTime]
  );

  const { yMin, yMax, yTicks } = useMemo(() => {
    let lo = 45;
    let hi = Math.max(highLimit + 45, 225);
    for (const p of visiblePoints) {
      if (p.mgdl - 12 < lo) lo = Math.max(30, p.mgdl - 12);
      if (p.mgdl + 20 > hi) hi = Math.min(400, p.mgdl + 20);
    }
    const ticks = unit === 'mmol/L'
      ? [54, 72, 108, 144, 180, 216, 252, 288, 324].filter((v) => v >= lo && v <= hi)
      : [50, 70, 100, 140, 180, 220, 260, 300, 350].filter((v) => v >= lo && v <= hi);
    return { yMin: lo, yMax: hi, yTicks: ticks };
  }, [visiblePoints, highLimit, unit]);

  const innerW = CHART_W - PAD.left - PAD.right;
  const innerH = CHART_H - PAD.top - PAD.bottom;

  const xOf = (ts: number) =>
    PAD.left + ((ts - minTime) / Math.max(1, maxTime - minTime)) * innerW;
  const yOf = (mgdl: number) =>
    PAD.top + (1 - (mgdl - yMin) / Math.max(1, yMax - yMin)) * innerH;

  // Build contiguous line segments (split on gaps > 25 min)
  const segments = useMemo(() => {
    const segs: { x1: number; y1: number; x2: number; y2: number; color: string }[] = [];
    for (let i = 1; i < visiblePoints.length; i++) {
      const a = visiblePoints[i - 1];
      const b = visiblePoints[i];
      if (b.timestamp - a.timestamp > 25 * 60_000) continue;
      const midVal = (a.mgdl + b.mgdl) / 2;
      const zone = getGlucoseZone(midVal, lowLimit, highLimit);
      segs.push({
        x1: xOf(a.timestamp),
        y1: yOf(a.mgdl),
        x2: xOf(b.timestamp),
        y2: yOf(b.mgdl),
        color: getZoneColorVar(zone),
      });
    }
    return segs;
  }, [visiblePoints, lowLimit, highLimit, minTime, maxTime, yMin, yMax]);

  const xTicks = useMemo(() => {
    const count = windowHours <= 6 ? 6 : windowHours <= 24 ? 6 : 7;
    const step = (maxTime - minTime) / count;
    const arr: { x: number; label: string }[] = [];
    for (let i = 0; i <= count; i++) {
      const ts = minTime + i * step;
      const d = new Date(ts);
      const label =
        windowHours > 48
          ? d.toLocaleDateString('es-MX', { weekday: 'short', day: 'numeric' })
          : d.toLocaleTimeString('es-MX', { hour: '2-digit', minute: '2-digit', hour12: false });
      arr.push({ x: xOf(ts), label });
    }
    return arr;
  }, [minTime, maxTime, windowHours]);

  const handlePointer = (clientX: number) => {
    if (!svgRef.current || visiblePoints.length === 0) return;
    const rect = svgRef.current.getBoundingClientRect();
    const relX = ((clientX - rect.left) / rect.width) * CHART_W;
    const targetTs =
      minTime + ((relX - PAD.left) / innerW) * (maxTime - minTime);

    let bestIdx = 0;
    let bestDist = Infinity;
    for (let i = 0; i < visiblePoints.length; i++) {
      const dist = Math.abs(visiblePoints[i].timestamp - targetTs);
      if (dist < bestDist) {
        bestDist = dist;
        bestIdx = i;
      }
    }
    setHoverIdx(bestIdx);
  };

  const hovered = hoverIdx !== null ? visiblePoints[hoverIdx] : null;
  const bandTop = yOf(Math.min(highLimit, yMax));
  const bandBottom = yOf(Math.max(lowLimit, yMin));

  return (
    <div className="relative w-full select-none">
      <svg
        ref={svgRef}
        viewBox={`0 0 ${CHART_W} ${CHART_H}`}
        className="w-full h-auto overflow-visible touch-none"
        role="img"
        aria-label="Gráfica de glucosa en el tiempo"
        onMouseMove={(e) => handlePointer(e.clientX)}
        onMouseLeave={() => setHoverIdx(null)}
        onTouchMove={(e) => {
          if (e.touches[0]) handlePointer(e.touches[0].clientX);
        }}
        onTouchEnd={() => setHoverIdx(null)}
      >
        {/* In-range corridor */}
        <rect
          x={PAD.left}
          y={bandTop}
          width={innerW}
          height={Math.max(0, bandBottom - bandTop)}
          fill="var(--band-fill)"
        />

        {/* Horizontal gridlines & Y ticks */}
        {yTicks.map((val) => {
          const y = yOf(val);
          const isThreshold = val === lowLimit || val === highLimit;
          return (
            <g key={val}>
              <line
                x1={PAD.left}
                x2={CHART_W - PAD.right}
                y1={y}
                y2={y}
                stroke={isThreshold ? 'var(--accent)' : 'var(--grid-line)'}
                strokeOpacity={isThreshold ? 0.35 : 1}
                strokeDasharray={isThreshold ? '5 4' : undefined}
                strokeWidth={isThreshold ? 1.2 : 1}
              />
              <text
                x={PAD.left - 10}
                y={y + 4}
                textAnchor="end"
                className="font-mono-num"
                fill="var(--muted)"
                fontSize="11"
              >
                {formatGlucose(val, unit)}
              </text>
            </g>
          );
        })}

        {/* Exact threshold lines if not already on ticks */}
        {[lowLimit, highLimit].map((lim) => {
          const y = yOf(lim);
          return (
            <line
              key={`lim-${lim}`}
              x1={PAD.left}
              x2={CHART_W - PAD.right}
              y1={y}
              y2={y}
              stroke={lim === lowLimit ? 'var(--low)' : 'var(--high)'}
              strokeOpacity={0.45}
              strokeDasharray="4 4"
              strokeWidth={1.1}
            />
          );
        })}

        {/* X axis ticks */}
        {xTicks.map((t, idx) => (
          <g key={idx}>
            <line
              x1={t.x}
              x2={t.x}
              y1={PAD.top}
              y2={CHART_H - PAD.bottom}
              stroke="var(--grid-line)"
              strokeWidth={1}
            />
            <text
              x={t.x}
              y={CHART_H - 12}
              textAnchor={idx === 0 ? 'start' : idx === xTicks.length - 1 ? 'end' : 'middle'}
              className="font-mono-num"
              fill="var(--muted)"
              fontSize="11"
            >
              {t.label}
            </text>
          </g>
        ))}

        {/* Treatment markers along bottom */}
        {visibleTreatments.map((t) => {
          const tx = xOf(t.timestamp);
          const ty = CHART_H - PAD.bottom - 7;
          const isInsulin = Boolean(t.insulin);
          const isCarbs = Boolean(t.carbs);
          const color = isCarbs ? '#0D8A6A' : isInsulin ? '#2563EB' : '#8B5CF6';
          return (
            <g key={t.id}>
              <line
                x1={tx}
                x2={tx}
                y1={PAD.top}
                y2={CHART_H - PAD.bottom}
                stroke={color}
                strokeOpacity={0.18}
                strokeDasharray="2 3"
              />
              <circle cx={tx} cy={ty} r={4.5} fill={color} stroke="var(--surface)" strokeWidth={1.5}>
                <title>
                  {`${t.eventType}${t.carbs ? ` · ${t.carbs}g CH` : ''}${t.insulin ? ` · ${t.insulin}U` : ''}${t.notes ? ` · ${t.notes}` : ''}`}
                </title>
              </circle>
            </g>
          );
        })}

        {/* Colored glucose trajectory */}
        {segments.map((seg, i) => (
          <line
            key={i}
            x1={seg.x1}
            y1={seg.y1}
            x2={seg.x2}
            y2={seg.y2}
            stroke={seg.color}
            strokeWidth={windowHours <= 12 ? 2.6 : 2}
            strokeLinecap="round"
          />
        ))}

        {/* Sparse dots when viewing short windows */}
        {windowHours <= 6 &&
          visiblePoints.map((p) => (
            <circle
              key={p.id}
              cx={xOf(p.timestamp)}
              cy={yOf(p.mgdl)}
              r={2.4}
              fill={getZoneColorVar(getGlucoseZone(p.mgdl, lowLimit, highLimit))}
            />
          ))}

        {/* Latest point pulse dot */}
        {visiblePoints.length > 0 && (() => {
          const last = visiblePoints[visiblePoints.length - 1];
          const lx = xOf(last.timestamp);
          const ly = yOf(last.mgdl);
          const lc = getZoneColorVar(getGlucoseZone(last.mgdl, lowLimit, highLimit));
          return (
            <g>
              <circle cx={lx} cy={ly} r={9} fill={lc} fillOpacity={0.18} />
              <circle cx={lx} cy={ly} r={4.5} fill={lc} stroke="var(--surface)" strokeWidth={2} />
            </g>
          );
        })()}

        {/* Hover crosshair */}
        {hovered && (() => {
          const hx = xOf(hovered.timestamp);
          const hy = yOf(hovered.mgdl);
          const zone = getGlucoseZone(hovered.mgdl, lowLimit, highLimit);
          const hc = getZoneColorVar(zone);
          return (
            <g>
              <line
                x1={hx}
                x2={hx}
                y1={PAD.top}
                y2={CHART_H - PAD.bottom}
                stroke="var(--ink)"
                strokeOpacity={0.28}
                strokeDasharray="3 3"
              />
              <circle cx={hx} cy={hy} r={6} fill={hc} stroke="var(--surface)" strokeWidth={2.2} />
            </g>
          );
        })()}
      </svg>

      {/* Floating readout on hover */}
      {hovered && (
        <div
          className="pointer-events-none absolute top-2 right-3 rounded-xl border px-3 py-2 text-xs shadow-sm backdrop-blur-md"
          style={{
            backgroundColor: 'color-mix(in srgb, var(--surface) 92%, transparent)',
            borderColor: 'var(--border)',
          }}
        >
          <div className="flex items-baseline gap-2">
            <span
              className="font-mono-num text-base font-bold"
              style={{
                color: getZoneColorVar(getGlucoseZone(hovered.mgdl, lowLimit, highLimit)),
              }}
            >
              {formatGlucose(hovered.mgdl, unit)} {unit}
            </span>
            <span style={{ color: 'var(--muted)' }}>
              {getZoneLabel(getGlucoseZone(hovered.mgdl, lowLimit, highLimit))}
            </span>
          </div>
          <div className="font-mono-num mt-0.5 text-[11px]" style={{ color: 'var(--muted)' }}>
            {new Date(hovered.timestamp).toLocaleString('es-MX', {
              weekday: 'short',
              hour: '2-digit',
              minute: '2-digit',
              hour12: false,
            })}
            {hovered.sensor ? ` · ${hovered.sensor}` : ''}
          </div>
        </div>
      )}

      {visiblePoints.length === 0 && (
        <div
          className="absolute inset-0 flex items-center justify-center text-sm"
          style={{ color: 'var(--muted)' }}
        >
          No hay lecturas en esta ventana de tiempo.
        </div>
      )}
    </div>
  );
}
