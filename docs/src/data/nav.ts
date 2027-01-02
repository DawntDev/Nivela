import { withBase } from '../lib/base';

export const NAV_GROUPS = ['Primeros pasos', 'Usar Nivela', 'Tu servidor', 'Red Mesh', 'Ayuda', 'Referencia'] as const;

export interface NavItem {
  title: string;
  href: string;
  summary: string;
  group: (typeof NAV_GROUPS)[number];
  keywords: string[];
}

export interface WalkthroughChapter {
  time: number;
  label: string;
  detail: string;
}

export interface WalkthroughVideo {
  id: string;
  badge: string;
  /** Nombre corto para su pestaña. */
  tab: string;
  title: string;
  summary: string;
  /** Segundos. */
  duration: number;
  webm: string;
  mp4: string;
  poster: string;
  /** 'phone' es vertical, 'wide' es apaisado. */
  aspect: 'wide' | 'phone';
  relatedHref: string;
  relatedLabel: string;
  chapters: WalkthroughChapter[];
}

export const NAV_ITEMS: NavItem[] = [
  {
    title: 'Empezar',
    href: '/empezar',
    summary: 'Elige cómo usar Nivela: solo con el teléfono, con el teléfono como servidor y Red Mesh, o con un servidor propio.',
    group: 'Primeros pasos',
    keywords: 'inicio bienvenida fuente de verdad instalar primera vez modos'.split(' '),
  },
  {
    title: 'Descargas y versiones',
    href: '/descargas',
    summary: 'Versión actual de la app, la Mesh y el servidor, y de dónde bajar cada cosa.',
    group: 'Primeros pasos',
    keywords: 'descargar version release apk binario instalar exe sha256 comprobar'.split(' '),
  },
  {
    title: 'Recorridos en video',
    href: '/recorridos',
    summary: 'Videos cortos grabados en la app y en la web.',
    group: 'Primeros pasos',
    keywords: 'video tutorial guiado onboarding qr demo'.split(' '),
  },
  {
    title: 'App Android',
    href: '/app',
    summary: 'Las cuatro pestañas, la predicción, las alarmas, los alimentos y los widgets.',
    group: 'Usar Nivela',
    keywords: 'android alarmas mesita noche luna dnd ocr alimentos widgets embebido 17580 calibrar'.split(' '),
  },
  {
    title: 'Sensores compatibles',
    href: '/sensores',
    summary: 'Qué sensores funcionan y cómo se empareja cada uno.',
    group: 'Usar Nivela',
    keywords: 'sensor aidex libre dexcom sibionics accu-chek caresens bluetooth nfc'.split(' '),
  },
  {
    title: 'Visor web',
    href: '/web',
    summary: 'La curva en vivo desde el navegador, reportes, enlaces compartidos y avisos.',
    group: 'Usar Nivela',
    keywords: 'web pwa iphone grafica prediccion agp reporte pdf mesita push'.split(' '),
  },
  {
    title: 'Instalar el servidor',
    href: '/servidor',
    summary: 'Paso a paso con Docker: generar el secreto, arrancar y vincular el teléfono.',
    group: 'Tu servidor',
    keywords: 'docker compose backend rust sqlite permisos admin qr env secreto secret api key openssl clave token instalar'.split(' '),
  },
  {
    title: 'Configuración',
    href: '/configuracion',
    summary: 'Todas las variables del servidor, sus valores por defecto y dónde se cambian.',
    group: 'Tu servidor',
    keywords: 'variables entorno env NIVELA_API_SECRET NIVELA_PORT NIVELA_PUBLIC_READ zona horaria puerto cambiar secreto vapid'.split(' '),
  },
  {
    title: 'Seguridad y HTTPS',
    href: '/seguridad',
    summary: 'Proteger tus datos, poner HTTPS y qué hacer si pierdes un teléfono o el secreto.',
    group: 'Tu servidor',
    keywords: 'https caddy traefik tailscale cloudflare tunnel proxy secreto perdido revocar token publico internet'.split(' '),
  },
  {
    title: 'Actualizar y respaldar',
    href: '/actualizar',
    summary: 'Pasar a una versión nueva, hacer copias y restaurarlas.',
    group: 'Tu servidor',
    keywords: 'actualizar update backup respaldo restaurar cron docker pull desinstalar mover'.split(' '),
  },
  {
    title: 'Red Mesh',
    href: '/mesh',
    summary: 'Instalar nodos en Linux, Raspberry Pi, Windows, macOS o un Android viejo.',
    group: 'Red Mesh',
    keywords: 'mesh bluetooth raspberry windows macos intel android wifi segura redes telefono esp32 rssi nodo codigo instalar'.split(' '),
  },
  {
    title: 'Comando nivela',
    href: '/comando-nivela',
    summary: 'Ver el estado de un nodo, sus registros, actualizarlo o quitarlo.',
    group: 'Red Mesh',
    keywords: 'cli terminal status log capture diag bluetooth restart update deactivate desinstalar nodo scan-only'.split(' '),
  },
  {
    title: 'Solución de problemas',
    href: '/problemas',
    summary: 'Qué revisar cuando no llegan lecturas, no carga la web o un nodo no aparece.',
    group: 'Ayuda',
    keywords: 'error falla no funciona 401 sin datos qr caducado puerto ocupado bluetooth ayuda'.split(' '),
  },
  {
    title: 'Preguntas frecuentes',
    href: '/preguntas',
    summary: 'Internet, iPhone, privacidad, varias personas y otras dudas comunes.',
    group: 'Ayuda',
    keywords: 'faq dudas iphone internet privacidad costo mmol nightscout'.split(' '),
  },
  {
    title: 'Flecha y predicciones',
    href: '/modelos',
    summary: 'Cómo se calculan la flecha, las predicciones y la alarma de baja, y cuánto aciertan.',
    group: 'Referencia',
    keywords: 'modelo algoritmo flecha tendencia prediccion historial baja alarma NV-T NV-G30 NV-G120 NV-EL30 error precision grafica'.split(' '),
  },
  {
    title: 'API',
    href: '/api',
    summary: 'Las rutas del servidor, cómo autenticarse y ejemplos con curl.',
    group: 'Referencia',
    keywords: 'api curl endpoint rest sse stream entries overview nightscout juggluco token integrar'.split(' '),
  },
  {
    title: 'Arquitectura',
    href: '/arquitectura',
    summary: 'Las piezas de Nivela, qué hace cada una y qué falta.',
    group: 'Referencia',
    keywords: 'arquitectura rust uniffi ios swift migracion roadmap compilar core'.split(' '),
  },
].map((item) => ({ ...item, href: withBase(item.href) }));

export const WALKTHROUGHS: WalkthroughVideo[] = [
  {
    id: 'app-sensor-onboarding',
    badge: 'App Android',
    tab: 'Emparejar sensor',
    title: 'Emparejar tu sensor',
    summary: 'Desde que abres Nivela hasta que ves tu primera lectura.',
    duration: 28.3,
    webm: '/videos/app-sensor-onboarding.webm',
    mp4: '/videos/app-sensor-onboarding.mp4',
    poster: '/videos/app-sensor-onboarding-poster.jpg',
    aspect: 'phone',
    relatedHref: '/sensores',
    relatedLabel: 'Ver sensores compatibles',
    chapters: [
      { time: 0, label: 'Toca «Emparejar sensor»', detail: 'Sale al abrir la app por primera vez. Después está en Hoy.' },
      { time: 2.7, label: 'Nivela busca por Bluetooth', detail: 'Ten el teléfono cerca del sensor. AiDEX X y LinX aparecen solos; los demás se añaden con NFC o con el código de la caja.' },
      { time: 6.9, label: 'Conecta tu sensor', detail: 'La lectura llega en unos segundos. Si el sensor es nuevo, espera a que termine de calentarse.' },
      { time: 14.5, label: 'Mira tu glucosa', detail: 'Desliza el dedo por la curva para ver cada lectura y cambia las horas que se muestran.' },
      { time: 21.5, label: 'Revisa cuánto le queda', detail: 'En la pestaña Sensor están los días que le quedan y la señal.' },
    ],
  },
  {
    id: 'app-mesita-alarmas',
    badge: 'App Android',
    tab: 'Mesita y alarmas',
    title: 'Modo mesita y alarmas',
    summary: 'La pantalla para la noche, y cómo se ve una alarma cuando suena.',
    duration: 29.8,
    webm: '/videos/app-mesita-alarmas.webm',
    mp4: '/videos/app-mesita-alarmas.mp4',
    poster: '/videos/app-mesita-alarmas-poster.jpg',
    aspect: 'phone',
    relatedHref: '/app#mesita',
    relatedLabel: 'Leer la guía',
    chapters: [
      { time: 0, label: 'Toca la luna', detail: 'Está arriba, en Hoy. Verás tu glucosa y la hora en grande, y la pantalla no se apaga.' },
      { time: 6.1, label: 'Sal cuando quieras', detail: 'El botón está arriba a la derecha.' },
      { time: 7.9, label: 'Revisa tus alarmas', detail: 'Cada una se enciende por separado, y puedes elegir el tono.' },
      { time: 16.0, label: 'Prueba una alarma', detail: 'Toca «Probar alarma ahora». Sale en el modo mesita, igual que una real.' },
      { time: 23.1, label: 'Silénciala', detail: 'Con el botón grande. En una alarma real, te dice a qué hora volverá a sonar.' },
    ],
  },
  {
    id: 'app-comidas',
    badge: 'App Android',
    tab: 'Comidas',
    title: 'Anotar una comida',
    summary: 'Busca el alimento y Nivela calcula los carbohidratos.',
    duration: 17.5,
    webm: '/videos/app-comidas.webm',
    mp4: '/videos/app-comidas.mp4',
    poster: '/videos/app-comidas-poster.jpg',
    aspect: 'phone',
    relatedHref: '/app#alimentos',
    relatedLabel: 'Leer la guía',
    chapters: [
      { time: 0, label: 'Toca el botón +', detail: 'Está en Hoy. Desde ahí también anotas insulina y ejercicio.' },
      { time: 3.4, label: 'Busca lo que comiste', detail: 'Escribe el nombre. También puedes escanear el código de barras.' },
      { time: 8.3, label: 'Elige cuánto', detail: 'Cambia las porciones y mira cuántos carbohidratos son.' },
      { time: 12.2, label: 'Regístralo', detail: 'Queda marcado en tu curva. Si te equivocas, toca «Deshacer».' },
    ],
  },
  {
    id: 'app-servidor-embebido',
    badge: 'App Android',
    tab: 'Compartir en Wi-Fi',
    title: 'Compartir en tu Wi-Fi',
    summary: 'Usa el teléfono como servidor para ver tu glucosa en otros equipos de tu casa y conectar nodos Mesh.',
    duration: 15.9,
    webm: '/videos/app-servidor-embebido.webm',
    mp4: '/videos/app-servidor-embebido.mp4',
    poster: '/videos/app-servidor-embebido-poster.jpg',
    aspect: 'phone',
    relatedHref: '/empezar#modo-embebido',
    relatedLabel: 'Leer la guía',
    chapters: [
      { time: 0, label: 'Abre Hogar', detail: 'Arriba dice de dónde vienen tus lecturas. Ahora, «Solo en este teléfono».' },
      { time: 4.2, label: 'Enciende el servidor', detail: 'Se enciende con un toque. Mientras esté activo no puedes conectar otro servidor.' },
      { time: 7.4, label: 'Usa el QR o la dirección', detail: 'Escanea el QR desde otro teléfono con Nivela, o abre la dirección en un navegador y escribe la clave.' },
      { time: 12.2, label: 'Comprueba que está activo', detail: 'La tarjeta de arriba cambia a «Este teléfono es tu servidor».' },
    ],
  },
  {
    id: 'app-vincular-homelab',
    badge: 'App y servidor',
    tab: 'Vincular servidor',
    title: 'Vincular tu teléfono con tu servidor',
    summary: 'Con el código de 6 caracteres que genera la web. Es la forma que funciona también sin HTTPS.',
    duration: 17.8,
    webm: '/videos/app-vincular-homelab.webm',
    mp4: '/videos/app-vincular-homelab.mp4',
    poster: '/videos/app-vincular-homelab-poster.jpg',
    aspect: 'phone',
    relatedHref: '/servidor#vincular',
    relatedLabel: 'Leer la guía',
    chapters: [
      { time: 0, label: 'Abre Hogar', detail: 'Es la última pestaña de la app.' },
      { time: 3.6, label: 'Toca «Vincular con QR»', detail: 'Si tu servidor tiene HTTPS, toca «Escanear QR» y ya está. Si no, sigue con el código.' },
      { time: 6.2, label: 'Escribe el código y la dirección', detail: 'El código sale en la web, en Configuración → Conectar teléfono o nodo. La dirección lleva http:// y :8088.' },
      { time: 11.4, label: 'Vincula', detail: 'El teléfono recibe su propia clave y empieza a subir tus lecturas.' },
    ],
  },
  {
    id: 'web-dashboard-recorrido',
    badge: 'Web',
    tab: 'Visor web',
    title: 'Recorrer el visor web',
    summary: 'La gráfica, el resumen, tu patrón de 24 horas y el modo mesita.',
    duration: 25.7,
    webm: '/videos/web-dashboard-recorrido.webm',
    mp4: '/videos/web-dashboard-recorrido.mp4',
    poster: '/videos/web-dashboard-recorrido-poster.png',
    aspect: 'wide',
    relatedHref: '/web',
    relatedLabel: 'Leer la guía',
    chapters: [
      { time: 0, label: 'Abre la web', detail: 'La cifra actual, la tendencia y la curva de las últimas horas.' },
      { time: 4, label: 'Cambia las horas', detail: 'De 3 horas a 7 días. La web recuerda lo que elegiste.' },
      { time: 10.5, label: 'Recorre la curva', detail: 'Pasa el cursor o el dedo para ver cada lectura.' },
      { time: 14, label: 'Mira tu resumen', detail: 'Tiempo en rango, promedio, tu patrón de 24 horas y tus eventos.' },
      { time: 20.5, label: 'Tema oscuro y modo mesita', detail: 'Una pantalla sencilla para dejarla encendida en la noche.' },
    ],
  },
].map((v) => ({
  ...v,
  webm: withBase(v.webm),
  mp4: withBase(v.mp4),
  poster: withBase(v.poster),
  relatedHref: withBase(v.relatedHref),
}));

export function getPrevNext(currentPath: string) {
  const clean = currentPath.replace(/\/+$/, '') || '/';
  const idx = NAV_ITEMS.findIndex((item) => (item.href.replace(/\/+$/, '') || '/') === clean);
  if (idx < 0) return { prev: null, next: null };
  return {
    prev: idx > 0 ? NAV_ITEMS[idx - 1] : null,
    next: idx < NAV_ITEMS.length - 1 ? NAV_ITEMS[idx + 1] : null,
  };
}
