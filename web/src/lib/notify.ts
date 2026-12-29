/** Notificaciones del sistema. El sonido no va aquí: la API no permite elegirlo (ver sound.ts). */

const TAG = 'nivela-glucosa';
export type NotifyStatus = 'granted' | 'default' | 'denied' | 'insecure' | 'unsupported';

export function notifyStatus(): NotifyStatus {
  if (!window.isSecureContext) return 'insecure';
  if (!('Notification' in window) || !('serviceWorker' in navigator)) return 'unsupported';
  return Notification.permission;
}

/**
 * Android solo admite notificaciones desde un service worker. Volver a registrarlo no busca una versión
 * nueva, y una vieja puede no saber recibir los avisos del servidor: se pide y se espera a que mande.
 */
export async function prepareNotifications(): Promise<void> {
  if (notifyStatus() !== 'granted') return;
  try {
    const reg = await navigator.serviceWorker.register('/sw.js');
    if (reg.active) await Promise.race([reg.update(), pause(8000)]);
    const next = reg.installing ?? reg.waiting;
    if (next) await Promise.race([activated(next), pause(5000)]);
  } catch {
    // Sin service worker, o sin red para actualizarlo, se sigue con lo que haya
  }
}

const pause = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const activated = (worker: ServiceWorker) =>
  new Promise<void>((resolve) => {
    const check = () => {
      if (worker.state === 'activated' || worker.state === 'redundant') resolve();
    };
    worker.addEventListener('statechange', check);
    check();
  });

export async function askPermission(): Promise<NotifyStatus> {
  if (notifyStatus() === 'default') await Notification.requestPermission();
  await prepareNotifications();
  return notifyStatus();
}

export async function showNotification(title: string, body: string, urgent: boolean, silent: boolean) {
  if (notifyStatus() !== 'granted') return;
  const options = {
    body,
    tag: TAG, // una nueva reemplaza a la anterior en vez de apilarse
    renotify: true,
    requireInteraction: urgent,
    silent,
    icon: '/icon-192.png',
    lang: 'es',
  } as NotificationOptions;
  try {
    const reg = await navigator.serviceWorker.getRegistration();
    if (reg?.active) await reg.showNotification(title, options);
    else {
      const n = new Notification(title, options);
      n.onclick = () => {
        window.focus();
        n.close();
      };
    }
  } catch {
    // El sonido y el aviso en la página siguen
  }
}

export async function clearNotifications() {
  if (notifyStatus() !== 'granted') return;
  const reg = await navigator.serviceWorker.getRegistration();
  for (const n of (await reg?.getNotifications({ tag: TAG })) ?? []) n.close();
}
