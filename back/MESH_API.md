# Nivela Mesh Coordinator API Contract

Contrato HTTP entre los nodos domésticos (`mesh/` en Linux/Raspberry Pi, ESP32, y apps móviles) y el servidor central (`back/`).

Los endpoints operativos de nodos Mesh (`POST /api/nivela/mesh/heartbeat`, `/ingest`, `/lease/acquire`, `/lease/release`) aceptan **únicamente un token revocable de Nodo Mesh** (`niv_dev_*` con rol `mesh-node`, obtenido al canjear un código generado por el administrador en `/api/nivela/devices/pair-code`). El secreto maestro `NIVELA_API_SECRET` y los tokens de teléfono (`role: "phone"`) son rechazados con `401`. Los endpoints administrativos (`PATCH`/`DELETE /api/nivela/mesh/nodes/{node_id}` y `POST .../tasks`) requieren `NIVELA_API_SECRET` o el token de un teléfono con permisos de administrador (`role: "phone-admin"`). Los endpoints de lectura (`GET`) respetan el modo de lectura normal (`NIVELA_PUBLIC_READ`, `?token=`, o `api-secret`).

---

## 1. Heartbeat y avistamientos pasivos BLE

`POST /api/nivela/mesh/heartbeat`

Cada nodo reporta periódicamente (cada 10–15 s) su salud y los sensores CGM detectados en escucha pasiva BLE (sin abrir GATT). El servidor suaviza el RSSI con media exponencial (EMA `α = 0.35`) y responde con las **directivas** de rol (`leader` vs `passive`) para ese nodo.

```json
{
  "nodeId": "cachyos-oficina",
  "name": "Laptop Oficina",
  "room": "Oficina",
  "platform": "linux-bluez",
  "capabilities": "passive,relay,update",
  "uptimeSecs": 420,
  "bluetoothSilentSecs": 2,
  "version": "0.2.1",
  "sightings": [
    {
      "sensorId": "x22000DEMO1",
      "sensorType": "aidex-x",
      "mac": "AA:BB:CC:11:22:33",
      "name": "AiDEX X-22000DEMO1",
      "rssi": -58,
      "connected": false
    }
  ]
}
```

`bluetoothSilentSecs` es opcional: segundos desde que el nodo oyó cualquier aparato Bluetooth, sea o no un sensor. Distingue un sensor lejos de una escucha parada. Lo mandan todos los nodos desde la 0.2.7. Android lo omite con la pantalla apagada, porque entonces solo entrega los anuncios de sensores.

Respuesta:
```json
{
  "ok": true,
  "serverTime": 1798528000000,
  "nodeId": "cachyos-oficina",
  "sightingsUpdated": 1,
  "directives": [
    {
      "sensorId": "x22000DEMO1",
      "role": "passive",
      "recommendedNodeId": "rpi-recamara",
      "activeLeaderNodeId": "rpi-recamara",
      "leaseExpiresAtMs": 1798528045000,
      "reason": "current_leader_strongest"
    }
  ],
  "tasks": [{ "id": "70a916ca170a", "type": "update" }]
}
```

### Tareas

`tasks` casi siempre viene vacío. Cada tarea se entrega una sola vez. El único tipo es `update`, y no lleva dirección ni comando: el nodo decide de dónde descarga. Un nodo que sabe actualizarse incluye `update` en `capabilities`.

El nodo cuenta el resultado en el siguiente heartbeat:

```json
{ "nodeId": "cachyos-oficina", "version": "0.2.1", "task": { "id": "70a916ca170a", "status": "failed", "detail": "installer", "log": "No se pudo detener el nodo." } }
```

- `status`: `done` o `failed`. `detail`: `up_to_date`, `download`, `installer` o `not_supported`.
- `log` (opcional): lo que escribió el actualizador al fallar, hasta 4000 caracteres. El servidor solo lo devuelve, dentro de `task`, a un administrador.
- Si el nodo se reinicia con otra versión, el servidor da la tarea por terminada sin necesidad de aviso, también si antes había fallado.
- Tras 10 minutos sin noticias, la tarea aparece como `failed` con `detail: "timeout"`.

---

## 2. Ingesta y *relay* de lecturas con deduplicación

`POST /api/nivela/mesh/ingest`

Envía lecturas de glucosa (`entries[]`, mismo formato agnóstico que `/api/nivela/entries`), avistamientos BLE opcionales (`sightings[]`) y metadatos del nodo.

- Dos lecturas del mismo sensor separadas por menos de 30 s son la misma. Una repetida nunca hace fallar el lote.
- El valor que manda el teléfono tiene prioridad sobre el de un nodo, llegue antes o después.
- Si varios nodos reportan la misma lectura, se conserva la primera, con el `node_id` y `rssi` de mejor señal.
- Con `400`, `413`, `422` o `500` el nodo parte el lote para encontrar la lectura que falla. Con cualquier otro error espera y reintenta.
- La lectura se guarda como la dio el sensor. Si el teléfono mandó su calibración, `sgv` la lleva aplicada en todas las respuestas y `rawSgv` trae el valor original.
- Emite evento SSE `"entries"` (o `"mesh"` si solo hubo cambios de señal).

---

### Calibraciones del teléfono

`PUT /api/nivela/calibrations` (administrador o teléfono; un nodo recibe `401`)

```json
[{ "sensorId": "x22000DEMO1", "past": false, "points": [{ "timeMs": 1766966400000, "a": 1.05, "b": -4.0 }] }]
```

- `valor · a + b`, en mg/dL. Pierde fuerza con el tiempo igual que en el teléfono: a los 5,5 días cuenta la mitad.
- Cada lectura usa la última calibración anterior a ella; con `past: true`, la última vale para todas.
- Sustituye las de los sensores que vienen. Con `points: []` se borran. Responde `{"ok":true,"changed":true}`.
- La cuenta está en `core/glucose/src/calibration.rs`, y el servidor del teléfono tiene la misma ruta.

---

## 3. Coordinación de relevo (*Leader Handoff* GATT)

La mayoría de los sensores CGM (Libre, Dexcom, AiDEX X, Sibionics, Accu-Chek) solo permiten **una conexión GATT activa** a la vez.

- `POST /api/nivela/mesh/lease/acquire`
  ```json
  { "nodeId": "rpi-recamara", "sensorId": "x22000DEMO1", "rssi": -54, "ttlSeconds": 45 }
  ```
  Reglas de elección:
  1. Solo nodos con capacidad `gatt` pueden ser líderes GATT.
  2. Histéresis de **+8 dB** en `rssiAvg` y permanencia mínima (*dwell*) de **45 s** antes de arrebatar el relevo a un líder sano (evita *flapping* entre habitaciones).
  3. Si el lease expira (`45 s`) o el líder pierde señal del sensor (`> 90 s`), el relevo es inmediato.

- `POST /api/nivela/mesh/lease/release`
  ```json
  { "nodeId": "rpi-recamara", "sensorId": "x22000DEMO1" }
  ```
  Relevo voluntario inmediato (al apagar un nodo o salir de casa).

---

## 4. Topología y métricas en vivo (para `web/` y diagnóstico)

- `GET /api/nivela/mesh/nodes` — lista de nodos registrados con estado `online`, `ageSeconds`, `room`, `platform`, `capabilities`, `version`, `entriesRelayed`, `sightingsCount`, `lastSensorId`, `lastRssi`, `sensorAgeSeconds` (hace cuánto oyó un sensor; `null` si nunca. `lastRssi` es de ese momento), `bluetoothAgeSeconds` (hace cuánto oyó cualquier aparato Bluetooth; falta si el nodo no lo manda) y, durante una hora tras pedirla, `task` (`id`, `type`, `status`: `pending`, `running`, `done` o `failed`, `detail`).
- `GET /api/nivela/mesh/topology` — mapa completo en vivo:
  - `onlineNodes`, `totalNodes`, `activeSensors`
  - `nodes[]`
  - `sensors[]`: por cada sensor detectado, el `recommendedNodeId` (fuente óptima), `selectionReason`, `activeLease` (líder GATT actual + contador de relevos), y `candidates[]` ordenados por `rssiAvg` con etiqueta de calidad (`excellent`, `good`, `fair`, `weak`).
- `PATCH /api/nivela/mesh/nodes/{node_id}` — renombra el nodo y/o cambia su habitación (`{ "name": "Laptop Oficina", "room": "Oficina" }`) y marca `user_locked = 1` para que futuros heartbeats no sobrescriban el nombre elegido por el usuario (requiere `NIVELA_API_SECRET` maestro).
- `POST /api/nivela/mesh/nodes/{node_id}/tasks` — pide al nodo que se actualice (`{ "type": "update" }`). Responde `202` con el nodo, `404` si no existe y `409` si no sabe actualizarse. Si ya hay una actualización en curso, no crea otra.
- `DELETE /api/nivela/mesh/nodes/{node_id}` — elimina un nodo dado de baja (requiere `NIVELA_API_SECRET` maestro).

---

## 5. Vinculación por QR y tokens por dispositivo

Pensado para emparejar teléfonos Android/iOS y nodos Mesh domésticos con un solo escaneo (sin escribir URLs ni secretos manualmente):

- `POST /api/nivela/devices/pair-code` (requiere `NIVELA_API_SECRET` maestro) — genera un código de un solo uso (`role`, `room`, `label`, `ttlMinutes`, por defecto `5`) y devuelve `code`, `createdAt`, `expiresAt`, `serverUrl` y `qrUri` (`nivela://pair?server=...&code=...&role=...`).
- `POST /api/nivela/devices/redeem` (público, protegido por el código de un solo uso) — canjea `{ "code": "...", "label": "Mi teléfono", "room": "" }` por un token revocable `deviceToken` (`niv_dev_*`) guardado como hash SHA-256 en SQLite.
- `GET /api/nivela/devices` (requiere `NIVELA_API_SECRET` maestro) — lista los dispositivos vinculados con su rol, habitación, `createdAt` y `lastSeen`.
- `DELETE /api/nivela/devices/{device_id}` (requiere `NIVELA_API_SECRET` maestro) — revoca inmediatamente el token del dispositivo.

Los tokens `niv_dev_*` se aceptan en los headers `x-device-token`, `api-secret`, `x-api-secret` o `Authorization: Bearer <token>`. Los tokens `role: "phone"` solo permiten leer y subir lecturas/eventos; los tokens `role: "mesh-node"` permiten además los endpoints de Mesh (`ingest`, `heartbeat`, `lease`).
