# Predicción de glucosa: hasta dónde se puede llegar

Investigación del 2026-12-29. Estado al 2027-01-01: **la corrección de 2 coeficientes es la predicción por defecto (app y web) y el diseño propuesto está en la app, en Ajustes → Avanzado, apagado.** La alarma de baja no cambió. El motor está en Rust (`core/glucose/`); lo usan la app, el servidor del teléfono y `back/`, y la web solo dibuja lo que recibe. Pendiente: usar los registros.

## Punto de partida
- El motor actual es una fórmula, no un modelo: recta ponderada de la última media hora, amortiguada, a 30 min.
- Entonces estaba duplicada en `domain/Forecast.kt` y `web/src/lib/forecast.ts`; hoy solo en `core/glucose/src/forecast/`.
- La alarma «baja en camino» (`domain/Alarms.kt`, `outlook`) usa la misma proyección (puntos de 25 y 30 min).
- No usa insulina ni comidas. `domain/ActiveDoses.kt` ya calcula lo que sigue activo.

## Medición 1: fórmula actual frente a modelos
Datos: 152 839 puntos de predicción de 39 personas con diabetes tipo 1. Cada modelo se prueba en personas que no
ha visto. RMSE medio por persona, en mg/dL. El port de la fórmula coincide con `forecast.ts` (diferencia ~1e-13).

| | 30 min | 60 | 90 | 120 | 180 | 240 |
|---|---|---|---|---|---|---|
| Repetir el último valor | 24,9 | 40,5 | 51,3 | 59,2 | 69,5 | 75,6 |
| Media de la persona (calculada a posteriori) | 57,7 | 57,6 | 57,6 | 57,6 | 57,6 | 57,6 |
| Nivela hoy, alargada | 24,2 | 42,2 | 55,0 | 64,3 | 76,4 | 83,5 |
| Nivela + 3 coeficientes | 22,0 | 36,4 | 45,5 | 51,3 | 57,2 | 59,7 |
| Regresión lineal (ridge) | 21,6 | 36,1 | 45,1 | 50,6 | 56,2 | 58,4 |
| LightGBM, solo sensor | 20,8 | 34,9 | 43,7 | 49,4 | 55,7 | 58,3 |
| R² de LightGBM | 0,87 | 0,64 | 0,44 | 0,28 | 0,07 | -0,02 |
| Semiancho de banda 68 % (LightGBM) | 16 | 28 | 36 | 42 | 48 | 51 |
| Semiancho de banda 80 % (LightGBM) | 23 | 39 | 49 | 56 | 64 | 67 |

- El margen actual a 30 min acierta el 70 % (promete dos de cada tres): está bien calibrado.
- Con insulina y comida registradas (33 personas), a 60 min: 34,1 → 33,7; conociendo además las futuras, 33,4.
- Entrenar también con el historial propio, a 60 min: 33,9 → 33,6 (último 30 % del tiempo de cada persona).

### Corrección barata, sin modelo
`valor = último + a × (proyección − último) + b × (media24h − último)`. Mejora a la actual en 39 de 39 personas.

| | 30 min | 60 | 90 | 120 |
|---|---|---|---|---|
| a | 0,62 | 0,51 | 0,44 | 0,38 |
| b | 0,11 | 0,26 | 0,40 | 0,52 |

### No usarla para la alarma de baja
Cuando la glucosa acaba por debajo de 70, la curva corregida predice de más: 12 mg/dL a 30 min, frente a 1,5 de la
fórmula actual. Todo modelo que minimiza el error medio tiene este sesgo. **Curva y alarma tienen que ir separadas.**

Clasificador propio para «habrá una lectura < 70»:

| Ventana | AUC | Solo con la glucosa actual | Sensibilidad con 90 % de especificidad |
|---|---|---|---|
| 30 min | 0,954 | 0,926 | 0,88 |
| 60 min | 0,904 | 0,850 | 0,71 |
| 120 min | 0,818 | 0,745 | 0,51 |
| 240 min | 0,725 | 0,647 | 0,35 |
| Noche, 7 h desde las 22-01 h | 0,637 | 0,605 | 0,26 |

A 30 min, con la misma especificidad (0,977), la alarma actual detecta el 49 % y el clasificador el 58 %. Se cuenta
por punto de predicción, no por episodio.

## Medición 2: patrones diarios, algoritmo genético y capas
Pregunta: ¿sirve aprender los patrones diarios de cada persona si no registra nada, y aprovechar los registros solo
cuando existan? **Sí.** Patrones = qué pasó a esa misma hora en los 14 días previos y tras los 40 momentos más
parecidos de su historial, siempre solo con pasado.

| RMSE, personas no vistas | 60 min | 120 | 240 |
|---|---|---|---|
| Nivela hoy, alargada | 42,2 | 64,3 | 83,5 |
| LightGBM, solo sensor | 34,9 | 49,4 | 58,3 |
| + patrones propios | 34,0 | 47,6 | 55,5 |
| + insulina y comida si existen (un único modelo) | 33,8 | 47,5 | 55,7 |

- Los patrones mejoran en 36, 36 y 37 de 39 personas (60, 120 y 240 min).
- Sin registros, el modelo por capas no empeora casi nada (35,1 frente a 35,0 a 60 min). Con registros gana poco:
  32,7 → 32,4 a 60 min; 45,9 → 45,7 a 120; nada a 240.
- R² aproximado con patrones (a partir del RMSE medio): 0,65 a 60 min, 0,3 a 120 y 0,07 a 240.
- Días de historial, mejora a 120 min: 0,5 mg/dL con menos de 3 días, 1,1 con 3-7, 2,7 con 7-14 y estable después.
  Conviene activar los patrones desde la primera semana.
- Riesgo de baja (AUC, sensor → patrones → capas): 60 min 0,902 → 0,907 → 0,908; 120 min 0,816 → 0,831 → 0,831;
  noche de 7 h 0,649 → 0,676 → 0,682.

### Algoritmo genético
Ajusta la fórmula (memoria, amortiguación y pesos de tendencia, media de 24 h, patrón diario y momentos parecidos).
Prueba en el último 30 % del tiempo de cada persona.

| RMSE | 60 min | 120 | Tiempo |
|---|---|---|---|
| Nivela hoy | 41,1 | 62,4 | |
| Genético, ajustado con otras personas | 33,8 | 47,2 | 3,3 s |
| Genético, ajustado con la propia persona | 33,4 | 46,9 | |
| Mínimos cuadrados, otras personas | 33,8 | 47,2 | 0,008 s |
| Mínimos cuadrados, ajustado a la persona | 33,5 | 46,9 | |

El genético funciona, pero empata con mínimos cuadrados, que tarda unas 400 veces menos y siempre da lo mismo. La
mejora viene de los patrones, no del método de ajuste. En esta prueba la fórmula con patrones rinde a la par que
LightGBM (no es la misma muestra que la tabla de arriba, así que no se comparan directamente).

### Diseño propuesto
1. **Capa 0, desde el primer día:** fórmula corregida con coeficientes de fábrica. No necesita registros.
2. **Capa 1, desde la primera semana:** patrón de la misma hora y momentos parecidos, calculados en el dispositivo.
3. **Capa 2, si hay registros:** insulina y carbohidratos activos. Si faltan, se marcan como desconocidos, no como cero.
4. **Ajuste personal:** recalcular los coeficientes cada noche por mínimos cuadrados, partiendo de los de fábrica.
   Usar los nuevos solo si ganan a los anteriores en los últimos días.
5. **Alarma de baja aparte**, con su clasificador; mientras tanto, la fórmula actual.
6. Todo en `nivela-core` (Rust), para no duplicar el motor en Kotlin y TypeScript.

Alcance: línea hasta 60 min, solo banda hasta 120 min, y nada de curva más allá.

## Lo que dicen los estudios
- [GlucoFM-Bench](https://arxiv.org/abs/2606.06881) (NeurIPS 2026, 15 datasets): con datos suficientes, una LSTM
  pequeña gana a Chronos-2, TimesFM y Moirai. A 90 min, todos entre 37 y 42 mg/dL. De noche el error a 30 min baja
  un 30 %; con la glucosa subiendo sube un 31 %.
- [MetaboNet-Bench](https://arxiv.org/abs/2606.18640): a 60 min, el mejor 33,2; LightGBM 34,5; último valor 41,5.
  Insulina y comidas mejoran 0,7 mg/dL a 30 min en el mejor modelo.
- [Diez redes en OhioT1DM](https://arxiv.org/abs/2109.02178): a 120 min explican como mucho el 16 % de la variación.
- [Modelos fundacionales y dieta](https://arxiv.org/abs/2609.11872): a 2 h, unos 29-31 mg/dL en su cohorte T1D (más
  estable: el último valor ya da 33,7).
- [Kushner 2020](https://par.nsf.gov/servlets/purl/10233653): 38 mg/dL a 120 min y 43 a 240, con un modelo por
  paciente y registros de insulina (24 personas). Es el mejor resultado a 4 h que encontré.
- [Loop](https://pmc.ncbi.nlm.nih.gov/articles/PMC11724010/): en simulación, unos 50 mg/dL a 4 h. Leído solo en
  resumen.
- [Accu-Chek SmartGuide](https://www.accu-chek.co.uk/hcp/products/smartguide-cgm): 2 h de curva y, para la noche, un
  riesgo a 7 h en vez de una curva. No encontré cifras publicadas de precisión.
- [Bajas nocturnas, más de un millón de noches](https://ide-research.net/papers/2019_AMIA_VU.pdf): AUC 0,84 a 6 h.
  Leído solo en resumen.

## Datos y licencias
- Usados aquí: [T1D-UOM](https://zenodo.org/records/17361905) (CC BY 4.0) y
  [HUPA-UCM](https://data.mendeley.com/datasets/3hbcscwz44/1) (CC BY 4.0 según GlucoFM-Bench).
- HUPA viene interpolado de 15 a 5 min y eso filtra el futuro: usar solo los puntos reales (lo hace `prep.py`).
- También CC BY 4.0: AZT1D, BrisT1D y ShanghaiT1DM. **MetaboNet es solo para uso no comercial.**
- La [guía europea MDCG 2019-11](https://health.ec.europa.eu/document/download/b45335c5-1679-4c71-a91c-fc7a4d37f12b_en)
  cita la «predicción» de enfermedad en la definición de producto sanitario. Clasificación de Nivela: sin confirmar.

## Límites de esta medición
39 personas, ninguna de ellas usuaria de Nivela. Los registros de insulina y comida son manuales y no se sabe cuánto
falta. Antes de publicar, repetir con el historial real.

## Repetir la medición
Los scripts están en `scripts/` y las salidas en `resultados/`. No se guardan los datos (unos 90 MB) ni el entorno.
1. Descargar los dos zip y extraerlos en `data/uom` y `data/hupa`.
2. `uv venv --python 3.12` y `uv pip install numpy pandas scikit-learn lightgbm`.
3. Desde la carpeta de scripts: `prep.py ../data all.pkl`, `ev.py reg`, `ev.py low`, `coef.py`, `pat.py` y
   `ev2.py reg|ga|low`. `pat.py` lee los datos de `../data`.
4. `parity.py <ruta a forecast.ts>` comprueba que el port sigue siendo fiel (requiere Node).

## Medición 3 (2027-01-02): NV-G30 y NV-G120 con el código Rust real
38 personas: 21 nuevas (20 de BrisT1D y T1GDUJA) y 17 de T1D-UOM, que ya se usó para ajustar. Un punto cada 15 min, NV-G120 reaprende cada 6 h
con solo el pasado y se compara con una lectura real a 2,5 min como mucho, sin interpolar. RMSE medio en las 21 nuevas:

| | 15 min | 30 | 60 | 90 | 120 |
|---|---|---|---|---|---|
| Repetir el último valor | 16,6 | 28,5 | 45,1 | 55,5 | 62,3 |
| NV-G30 | 14,8 | 25,9 | | | |
| NV-G120 | 13,5 | 24,2 | 38,3 | 45,7 | 49,7 |

- NV-G120 gana a NV-G30 a 30 min en 20 de 21 (1,7 mg/dL; IC95 1,4 a 2,0), también con menos de 3 días de historial (24,6 frente a 25,4).
- El margen de NV-G120 acierta el 68 %; el de NV-G30, el 62 % (promete dos de cada tres): algo estrecho.
- Bajadas de 70 a los 30 min que ve la línea: NV-G30 17 %, NV-G120 12 %. No usarlas para alarmas.
- Todo en `resultados/nv-g_38personas.txt`; scripts en `scripts/nv-g/` (en Docker con `rust:1-slim-bookworm`, 100 s).
- Aviso: U2304 (T1D-UOM) tiene dos sensores mezclados (11 706 saltos de más de 40 mg/dL en 6 min o menos). Está en las 17 de T1D-UOM, no en las 21 nuevas.

## Medición 4 (2027-01-02): NV-G30 mejorado (programado en `core/glucose/src/forecast/engine.rs`)
Ajustado con un grupo y probado en el otro, sin U2304: 21 nuevas y 16 de T1D-UOM. RMSE a 30 min:

| | 21 nuevas | 16 T1D-UOM |
|---|---|---|
| NV-G30 anterior | 25,91 | 22,89 |
| **NV-G30 nuevo, con tope** | 25,2 | 22,24 |
| Fórmula nueva sola, sin promediar con la anterior | 24,77 | 22,06 |
| Red de 8 neuronas con las mismas entradas | 24,60 | 21,90 |
| Árboles con todo (techo) | 23,7 | 21,4 |

- Entradas: pendientes de memoria 9 y 20 (ve si frena o acelera), distancia al promedio de 24 h, rebote por debajo de 80 y freno de la bajada por debajo de 130. Se calcula a 15 y 30 min y se unen con una curva.
- Tope: con pendiente de -0,5 o menos la línea nunca sube. Cuesta 0,1 de error. Con el tope en -1 y sin exigir que no suba, desde 65 dibujaba 65 -> 61 -> 65.
- Con los coeficientes finales y el código real (`check.py`), mejora a 30 min en 36 de 37 personas; la otra empeora 0,08.
- Mirar puntos sueltos (hace 5, 10, 15 min) gana en datos públicos pero empeora con lecturas de cada minuto: usar pendientes.
- Margen según pendiente, variación del día y nivel: acierta 66 y 70 %.
- **Lo que empeora:** de las veces que acaba por debajo de 70, la línea lo ve el 8 o 9 % (antes 17 %). La alarma debe seguir con NV-EL30 (51 %).
- Scripts en `scripts/nv-g/mejora/`.
