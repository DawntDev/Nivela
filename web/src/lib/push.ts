import type { GlucoseUnit } from '../types';
import type { AlarmKind, AlertSettings } from './alerts';
import { notifyStatus, prepareNotifications } from './notify';

/**
 * Avisos que manda el servidor aunque la página esté cerrada (Web Push). Contrato: back/PUSH_API.md.
 * Solo con el servidor que sirve esta página: así cada dispositivo queda suscrito una vez.
 */
export interface PushAuth {
  apiSecret: string;
  shareToken?: string;
}
export type PushStatus = 'off' | 'on' | 'unavailable' | 'failed';

/** El navegador o el servidor no ofrecen push: reintentar no sirve. */
class Unavailable extends Error {}

async function call<T>(path: string, auth: PushAuth, body?: unknown): Promise<T> {
  const query = auth.shareToken ? `?${new URLSearchParams({ token: auth.shareToken })}` : '';
  const headers: Record<string, string> = {};
  if (body) headers['content-type'] = 'application/json';
  if (auth.apiSecret.trim()) headers['api-secret'] = auth.apiSecret.trim();
  const res = await fetch(`/api/nivela/push/${path}${query}`, {
    method: body ? 'POST' : 'GET',
    headers,
    body: body ? JSON.stringify(body) : undefined,
    keepalive: true, // silenciar y cerrar la pestaña enseguida también debe llegar
  });
  if (res.status === 404 && !body) throw new Unavailable();
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  if (!res.headers.get('content-type')?.includes('json')) throw new Unavailable();
  return (await res.json()) as T;
}

export const bytes = (base64url: string) =>
  Uint8Array.from(atob(base64url.replace(/-/g, '+').replace(/_/g, '/')), (c) => c.charCodeAt(0));

function sameKey(sub: PushSubscription, key: Uint8Array): boolean {
  const used = sub.options.applicationServerKey;
  if (!used) return false;
  const a = new Uint8Array(used);
  return a.length === key.length && a.every((v, i) => v === key[i]);
}

async function current(): Promise<PushSubscription | null> {
  if (notifyStatus() !== 'granted' || !('PushManager' in window)) return null;
  const reg = await navigator.serviceWorker.getRegistration();
  return (await reg?.pushManager.getSubscription()) ?? null;
}

// De una en una: activar, cambiar un límite y desactivar seguidos deben llegar en ese orden
let queue: Promise<unknown> = Promise.resolve();
function inOrder<T>(task: () => Promise<T>): Promise<T> {
  const run = queue.then(task, task);
  queue = run.catch(() => undefined);
  return run;
}

/** Lo que el servidor necesita saber de este dispositivo. */
export const pushSettings = ({ zones, stale }: AlertSettings) => ({
  settings: {
    on: true,
    zones: Object.fromEntries(Object.entries(zones).map(([id, { tone: _tone, fileName: _file, ...rule }]) => [id, rule])),
  },
  staleMinutes: stale.on ? stale.minutes : 0,
});

/** Suscribe este dispositivo, o le manda al servidor los límites y la unidad de ahora. */
export function syncPush(settings: AlertSettings, unit: GlucoseUnit, auth: PushAuth): Promise<PushStatus> {
  return inOrder(async () => {
    if (notifyStatus() !== 'granted') return 'off';
    if (!('PushManager' in window)) return 'unavailable';
    try {
      const { enabled, publicKey } = await call<{ enabled: boolean; publicKey: string }>('vapid-key', auth);
      if (!enabled) return 'unavailable';
      const key = bytes(publicKey);
      await prepareNotifications();
      const { pushManager } = await navigator.serviceWorker.ready;
      let sub = await pushManager.getSubscription();
      // Si el servidor estrenó llave, la suscripción anterior ya no recibe nada
      if (sub && !sameKey(sub, key)) {
        await sub.unsubscribe();
        sub = null;
      }
      sub ??= await pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key });
      await call('subscribe', auth, {
        subscription: sub.toJSON(),
        unit,
        ...pushSettings(settings),
      });
      return 'on';
    } catch (err) {
      return err instanceof Unavailable ? 'unavailable' : 'failed';
    }
  });
}

/** Da de baja el dispositivo. Aunque el servidor no conteste, su dirección de envío deja de existir. */
export function stopPush(auth: PushAuth | null): Promise<void> {
  return inOrder(async () => {
    const sub = await current();
    if (!sub) return;
    if (auth) await call('unsubscribe', auth, { endpoint: sub.endpoint }).catch(() => undefined);
    await sub.unsubscribe();
  });
}

/** Lo silenciado aquí tampoco debe repetirlo el servidor. */
export async function snoozePush(auth: PushAuth, zone: AlarmKind): Promise<void> {
  const sub = await current();
  if (sub) await call('snooze', auth, { endpoint: sub.endpoint, zone }).catch(() => undefined);
}

/** Envío real, de ida y vuelta por el servidor. Antes deja el dispositivo al día, y si se había perdido repite. */
export async function testPush(settings: AlertSettings, unit: GlucoseUnit, auth: PushAuth, zone: AlarmKind = 'very-low'): Promise<boolean> {
  for (const wait of [0, 2000, 4000]) {
    if (wait) await new Promise((r) => setTimeout(r, wait));
    if ((await syncPush(settings, unit, auth)) !== 'on') continue;
    try {
      const sub = await current();
      if (!sub) continue;
      await call('test', auth, { endpoint: sub.endpoint, zone });
      return true;
    } catch {
      // Se registra de nuevo en la siguiente vuelta
    }
  }
  return false;
}
