// Muestra los avisos, también los que manda el servidor con la página cerrada, y abre Nivela al
// tocarlos. No guarda nada en caché ni intercepta la red.
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));

self.addEventListener('push', (event) => event.waitUntil(onPush(event)));

async function onPush(event) {
  let data = {};
  try {
    data = event.data.json();
  } catch {
    // Sin contenido legible: se avisa igual, el navegador lo exige
  }
  // Con la alarma ya sonando en una pestaña, la notificación solo se actualiza, sin otro sonido
  const ringing = data.tag === 'nivela-glucosa' && (await isRinging());
  await self.registration.showNotification(data.title || 'Nivela: revisa tu glucosa', {
    body: data.body || 'Abre Nivela para ver tu última lectura.',
    tag: data.tag || 'nivela-glucosa',
    renotify: !ringing,
    silent: ringing,
    requireInteraction: data.zone !== 'stale',
    timestamp: data.timestamp,
    icon: '/icon-192.png',
    lang: 'es',
  });
}

/** Pregunta a las pestañas abiertas; una congelada no contesta y cuenta como que no suena. */
async function isRinging() {
  const pages = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  const answers = pages.map(
    (page) =>
      new Promise((resolve) => {
        const { port1, port2 } = new MessageChannel();
        port1.onmessage = (e) => resolve(e.data === true);
        setTimeout(() => resolve(false), 400);
        page.postMessage({ type: 'nivela-ringing' }, [port2]);
      })
  );
  return (await Promise.all(answers)).includes(true);
}

self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  event.waitUntil(
    (async () => {
      const open = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
      if (open.length) await open[0].focus();
      else await self.clients.openWindow('/');
    })()
  );
});
