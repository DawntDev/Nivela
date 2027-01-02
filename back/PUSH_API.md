# Nivela Backend — Contrato Web Push (VAPID)

El servidor en Rust (`back/`) implementa **Web Push** completo (RFC 8292 VAPID ES256 + RFC 8291 `aes128gcm`) alineado con `web/src/lib/alerts.ts`.

## 1. Obtener llave pública VAPID
`GET /api/nivela/push/vapid-key`
- Acepta `?token=<shareToken>` o `api-secret` (en LAN con `NIVELA_PUBLIC_READ=true` funciona sin credenciales).
- Respuesta:
```json
{
  "enabled": true,
  "publicKey": "<base64url uncompressed P-256 key (65 bytes)>"
}
```

## 2. Suscribir o actualizar límites/zonas del dispositivo
`POST /api/nivela/push/subscribe`
- Acepta directamente el objeto `PushSubscription.toJSON()` del navegador y el `AlertSettings` de `web/src/lib/alerts.ts`:
```json
{
  "subscription": {
    "endpoint": "https://...",
    "keys": { "p256dh": "...", "auth": "..." }
  },
  "label": "Teléfono / navegador (opcional)",
  "unit": "mg/dL",
  "settings": {
    "on": true,
    "zones": {
      "very-low": { "on": true, "limit": 60 },
      "low": { "on": false, "limit": 70 },
      "forecast": { "on": false },
      "high": { "on": false, "limit": 180, "repeat": 60 },
      "very-high": { "on": true, "limit": 270 },
      "rate": { "on": false }
    }
  },
  "staleMinutes": 0
}
```
- Qué alarma suena y cuándo se repite lo decide `core/glucose/src/alarms.rs`, el mismo código que usa la página. La explicación para el usuario está en `docs/src/pages/modelos.astro`.
- `forecast` es «Baja en camino» y usa el límite de `low`, aunque `low` esté apagada. `rate` es «Cambio rápido»: 3 mg/dL por minuto o más.
- `high` repite cada `repeat` minutos (15 a 240) mientras siga alta.
- `low`, `forecast`, `high` y `rate` quedan apagadas si no vienen en la petición.
- Llamar de nuevo con el mismo `endpoint` actualiza `enabled`, `unit`, límites y zonas sin duplicar la suscripción.

## 3. Silenciar (snooze) o cancelar suscripción
- `POST /api/nivela/push/snooze`
  `{ "endpoint": "https://...", "zone": "low" }`
  - `zone` es la alarma que atendió la persona: `very-low`, `low`, `forecast`, `falling`, `very-high`, `high` o `rising`. Sin ella, la última que se envió.
  - Descansa 15 minutos; `high`, los de su `repeat`. Con `minutes` (1 a 240) descansa eso.
- `POST /api/nivela/push/unsubscribe` (o `DELETE /api/nivela/push/subscribe`)
  `{ "endpoint": "https://..." }`

## 4. Probar envío push real
- `POST /api/nivela/push/test`
  `{ "endpoint": "https://...", "zone": "very-low" }`, con los mismos nombres que al silenciar.

## 5. Payload que recibe `sw.js` en el evento `push`
```json
{
  "title": "Glucosa muy baja: 56 mg/dL",
  "body": "Bajando rápido (-6 mg/dL). Tu límite es 60 mg/dL · x22000DEMO1.",
  "zone": "very-low",
  "tag": "nivela-glucosa",
  "urgent": true,
  "url": "/",
  "sgv": 56,
  "unit": "mg/dL",
  "timestamp": 1798527062000
}
```

### Notas para integrar en `web/`
1. **Rangos y activación:** se configuran en `AlertsModal` / `useAlerts.ts`; al activar avisos o cambiar límites/zonas/unidad, sincronizar con `POST /api/nivela/push/subscribe`. Al desactivar avisos, llamar `POST /api/nivela/push/unsubscribe`.
2. **Al silenciar:** avisar a `POST /api/nivela/push/snooze` para que el servidor no repita el push antes de tiempo.
3. **Sonidos personalizados vs. segundo plano:** cuando la pestaña está abierta, `useAlerts.ts` reproduce el sonido elegido (`sound.ts`); cuando está cerrada, `sw.js` muestra la notificación del sistema (`self.registration.showNotification(data.title, { body: data.body, tag: data.tag, renotify: true, requireInteraction: data.urgent, icon: '/icon-192.png', data })`). Si hay una pestaña ya visible (`client.visibilityState === 'visible'`), `sw.js` puede omitir la notificación duplicada o avisarle vía `postMessage`.
