export type GlucoseUnit = 'mg/dL' | 'mmol/L';

export type TrendDirection =
  | 'DoubleUp'
  | 'SingleUp'
  | 'FortyFiveUp'
  | 'Flat'
  | 'FortyFiveDown'
  | 'SingleDown'
  | 'DoubleDown'
  | 'NONE';

export interface GlucosePoint {
  id: string;
  timestamp: number; // epoch ms
  mgdl: number;
  direction: TrendDirection;
  deltaMgdl?: number;
  sensor?: string;
}

export interface TreatmentEvent {
  id: string;
  timestamp: number; // epoch ms
  /** Nombre para mostrar. */
  eventType: string;
  /** El tipo tal como está en el servidor, para no cambiarlo al corregir. */
  type?: string;
  carbs?: number;
  insulin?: number;
  duration?: number;
  /** Medición capilar, en mg/dL. Solo se anota: no calibra el sensor. */
  glucose?: number;
  notes?: string;
  enteredBy?: string;
}

export interface ClinicalStats {
  count: number;
  averageMgdl: number;
  stdDevMgdl: number;
  cvPercent: number;
  gmiPercent: number;
  veryLowPct: number; // < 54
  lowPct: number; // 54 - (lowLimit - 1)
  inRangePct: number; // lowLimit - highLimit
  highPct: number; // (highLimit + 1) - 250
  veryHighPct: number; // > 250
  minMgdl: number;
  maxMgdl: number;
}

export interface AgpBucket {
  hour: number; // 0..23
  count: number;
  p10: number;
  p25: number;
  p50: number;
  p75: number;
  p90: number;
}

export interface ConnectionConfig {
  mode: 'demo' | 'nivela';
  baseUrl: string;
  apiSecret: string;
  /** Token de un enlace compartido de solo lectura (servidor Nivela). */
  shareToken?: string;
  refreshSeconds: number;
}
