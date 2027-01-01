/** Con una lectura más vieja que esto, la tendencia ya no dice nada del presente. */
const FORECAST_FRESH_MS = 10 * 60_000;

/** En ventanas más largas, la predicción no se distinguiría del borde. */
export const FORECAST_MAX_HOURS = 12;

/**
 * Un punto de la predicción, en mg/dL. La calcula el servidor (`core/glucose`); la web solo la dibuja. El primero es la
 * última lectura, y `low` y `high` encierran unos dos de cada tres desenlaces.
 */
export interface ForecastPoint {
  timestamp: number;
  mgdl: number;
  low: number;
  high: number;
  /** Falso si queda tan lejos que solo se enseña su margen. */
  line: boolean;
}

/** Lo que mandó el servidor, mientras siga siendo de ahora: sin conexión se quedaría en pantalla. */
export const freshForecast = (forecast: ForecastPoint[] | undefined, nowMs: number): ForecastPoint[] =>
  forecast?.length && nowMs - forecast[0].timestamp <= FORECAST_FRESH_MS ? forecast : [];
