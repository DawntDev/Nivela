// Solo muestra avisos y abre Nivela al tocarlos. No guarda nada en caché ni intercepta la red.
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));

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
