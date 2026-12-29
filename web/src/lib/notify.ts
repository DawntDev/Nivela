/** Notificaciones del sistema. El sonido no va aquí: la API no permite elegirlo (ver sound.ts). */

const TAG = 'nivela-glucosa';
export type NotifyStatus = 'granted' | 'default' | 'denied' | 'insecure' | 'unsupported';

export function notifyStatus(): NotifyStatus {
  if (!window.isSecureContext) return 'insecure';
  if (!('Notification' in window) || !('serviceWorker' in navigator)) return 'unsupported';
  return Notification.permission;
}

/** Android solo admite notificaciones desde un service worker. */
export async function prepareNotifications(): Promise<void> {
  if (notifyStatus() !== 'granted') return;
  try {
    await navigator.serviceWorker.register('/sw.js');
  } catch {
    // Sin service worker se intenta con el constructor clásico
  }
}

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
