export interface NavItem {
  title: string;
  href: string;
  summary: string;
  group: 'Inicio' | 'Guías' | 'Sistema';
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
  title: string;
  summary: string;
  duration: string;
  webm: string;
  mp4: string;
  poster: string;
  aspect: 'wide' | 'stage';
  relatedHref: string;
  relatedLabel: string;
  chapters: WalkthroughChapter[];
}

export const NAV_ITEMS: NavItem[] = [
  {
    title: 'Recorridos en video',
    href: '/recorridos',
    summary: 'Videos paso a paso para emparejar sensores, activar el servidor embebido, vincular por QR y usar la web.',
    group: 'Inicio',
    keywords: ['video', 'tutorial', 'guiado', 'onboarding', 'qr', 'demo'],
  },
  {
    title: 'Empezar en 5 minutos',
    href: '/empezar',
    summary: 'Elige tu fuente de verdad: solo teléfono, servidor embebido en Wi-Fi o servidor propio con Docker.',
    group: 'Inicio',
    keywords: ['inicio', 'fuente de verdad', 'instalar', 'primera vez', 'modos'],
  },
  {
    title: 'App Android',
    href: '/app',
    summary: 'Pestañas Hoy, Historial, Sensor y Hogar; predicción a 30 min, alarmas DND, alimentos con OCR y widgets.',
    group: 'Guías',
    keywords: ['android', 'alarmas', 'dnd', 'ocr', 'alimentos', 'widgets', 'embebido', '17580'],
  },
  {
    title: 'Sensores compatibles',
    href: '/sensores',
    summary: 'Catálogo interactivo de las 13 familias CGM (AiDEX X, Libre 2/3, Dexcom, Sibionics, Accu-Chek y más).',
    group: 'Guías',
    keywords: ['sensor', 'aidex', 'libre', 'dexcom', 'sibionics', 'accu-chek', 'caresens', 'bluetooth', 'nfc'],
  },
  {
    title: 'Visor Web (PWA)',
    href: '/web',
    summary: 'Curva en tiempo real por SSE, predicción punteada, medición de tramos, AGP 24 h, PDF y modo mesita.',
    group: 'Guías',
    keywords: ['web', 'pwa', 'iphone', 'grafica', 'prediccion', 'agp', 'reporte', 'pdf', 'mesita', 'push'],
  },
  {
    title: 'Servidor propio (Backend)',
    href: '/servidor',
    summary: 'Despliegue con Docker Compose, 3 niveles de permisos, vinculación por QR, enlaces y respaldos SQLite WAL.',
    group: 'Sistema',
    keywords: ['docker', 'backend', 'rust', 'sqlite', 'permisos', 'admin', 'qr', 'backup', 'env', 'https'],
  },
  {
    title: 'Red Mesh doméstica',
    href: '/mesh',
    summary: 'Nodos BLE pasivos sin Docker para Linux/Pi, Windows, macOS, Android y ESP32 con leader handoff.',
    group: 'Sistema',
    keywords: ['mesh', 'bluetooth', 'raspberry', 'windows', 'macos', 'esp32', 'rssi', 'handoff', 'lease'],
  },
  {
    title: 'Arquitectura y Roadmap',
    href: '/arquitectura',
    summary: 'Cómo encajan app/, core/ (Rust UniFFI), back/, web/ y mesh/, migración Fase 4.5, iOS y compatibilidad.',
    group: 'Sistema',
    keywords: ['arquitectura', 'rust', 'uniffi', 'ios', 'swift', 'migracion', 'nightscout', 'juggluco'],
  },
];

export const WALKTHROUGHS: WalkthroughVideo[] = [
  {
    id: 'app-sensor-onboarding',
    badge: 'Recorrido 01 · App Android',
    title: 'Emparejar tu primer sensor desde cero',
    summary: 'De abrir Nivela por primera vez a ver tu glucosa en vivo con predicción a 30 min y rango guardado.',
    duration: '0:11',
    webm: '/videos/app-sensor-onboarding.webm',
    mp4: '/videos/app-sensor-onboarding.mp4',
    poster: '/videos/app-sensor-onboarding-poster.png',
    aspect: 'stage',
    relatedHref: '/sensores',
    relatedLabel: 'Ver los 13 sensores compatibles',
    chapters: [
      { time: 0, label: 'Bienvenida sensor-primero', detail: 'Toca «Emparejar sensor» sin tener que configurar servidores antes.' },
      { time: 2.3, label: 'Búsqueda Bluetooth automática', detail: 'Detecta AiDEX X / LinX al instante y ofrece NFC o QR para Libre, Dexcom y Sibionics.' },
      { time: 5.5, label: 'Curva en vivo + predicción', detail: 'Ves tu lectura actual, la línea punteada a 30 min y tu último rango queda guardado.' },
    ],
  },
  {
    id: 'app-servidor-embebido',
    badge: 'Recorrido 02 · Sin servidor propio',
    title: 'Activar el servidor embebido (:17580)',
    summary: 'Convierte tu teléfono en un servidor Rust en tu Wi-Fi con QR de conexión y visor web integrado.',
    duration: '0:08',
    webm: '/videos/app-servidor-embebido.webm',
    mp4: '/videos/app-servidor-embebido.mp4',
    poster: '/videos/app-servidor-embebido-poster.png',
    aspect: 'stage',
    relatedHref: '/empezar',
    relatedLabel: 'Comparar modos de conexión',
    chapters: [
      { time: 0, label: 'Fuente de verdad en Hogar', detail: 'La tarjeta superior confirma que hoy todo vive «Solo en este teléfono».' },
      { time: 2.4, label: 'Encender servidor local', detail: 'Al activarlo, la opción de servidor externo se desactiva con aviso claro y aparece tu QR.' },
      { time: 5.4, label: 'Abrir en navegador o segundo teléfono', detail: 'Escanea nivela://connect o entra a http://<ip>:17580 desde cualquier navegador en tu Wi-Fi.' },
    ],
  },
  {
    id: 'app-vincular-homelab',
    badge: 'Recorrido 03 · Con servidor propio',
    title: 'Vincular tu teléfono con código QR',
    summary: 'Conecta la app Android a tu backend Nivela en un paso, sin escribir URLs ni secretos largos.',
    duration: '0:08',
    webm: '/videos/app-vincular-homelab.webm',
    mp4: '/videos/app-vincular-homelab.mp4',
    poster: '/videos/app-vincular-homelab-poster.png',
    aspect: 'stage',
    relatedHref: '/servidor',
    relatedLabel: 'Guía del servidor propio',
    chapters: [
      { time: 0, label: 'Crear QR en Nivela Web', detail: 'El admin genera un código de un solo uso (caduca en 5 min) desde Configuración.' },
      { time: 2.4, label: 'Escanear y canjear token', detail: 'La app recibe un token revocable con rol phone (lee y sube datos, sin permisos de admin).' },
      { time: 4.9, label: 'Estado conectado limpio', detail: 'Muestra «Tu sensor → tu servidor» y apaga automáticamente el servidor embebido.' },
    ],
  },
  {
    id: 'web-dashboard-recorrido',
    badge: 'Recorrido 04 · Web PWA real',
    title: 'Recorrido completo del visor Web',
    summary: 'Grabado en vivo sobre Nivela Web (Modo Demo): splash animado, rangos, scrubbing, AGP 24 h y modo mesita.',
    duration: '0:17',
    webm: '/videos/web-dashboard-recorrido.webm',
    mp4: '/videos/web-dashboard-recorrido.mp4',
    poster: '/videos/web-dashboard-recorrido-poster.png',
    aspect: 'wide',
    relatedHref: '/web',
    relatedLabel: 'Explorar funciones de la Web',
    chapters: [
      { time: 0, label: 'Splash animado + gráfica', detail: 'Trazo de la «n» Pico, curva con predicción a 30 min y onda en el punto vivo.' },
      { time: 3.0, label: 'Rangos y scrubbing', detail: 'Cambia entre 3 h, 6 h y 12 h y desliza el cursor sobre cualquier lectura.' },
      { time: 9.0, label: 'Resumen TIR y patrón AGP 24 h', detail: 'Métricas clínicas (promedio, GMI, variabilidad) y tu patrón de 7 días hora por hora.' },
      { time: 13.8, label: 'Tema Medianoche y Modo Mesita', detail: 'Transición suave a modo oscuro y vista nocturna gigante con pantalla activa.' },
    ],
  },
  {
    id: 'app-alarmas-alimentos',
    badge: 'Recorrido 05 · Uso diario',
    title: 'Alarmas que rompen silencio y OCR de alimentos',
    summary: 'Configura alertas críticas sobre No Molestar y actualiza tablas nutrimentales con revisión visual.',
    duration: '0:09',
    webm: '/videos/app-alarmas-alimentos.webm',
    mp4: '/videos/app-alarmas-alimentos.mp4',
    poster: '/videos/app-alarmas-alimentos-poster.png',
    aspect: 'stage',
    relatedHref: '/app',
    relatedLabel: 'Ver guía completa de la App',
    chapters: [
      { time: 0, label: 'Alarmas críticas y DND', detail: 'Activa alerta urgente, baja en camino a 30 min y abrir la app al sonar.' },
      { time: 3.5, label: 'Catálogo por país + cámara', detail: 'Busca alimentos offline o toma foto a la etiqueta nutrimental.' },
      { time: 6.0, label: 'Diff visual antes de guardar', detail: 'Compara los valores anteriores contra los leídos por OCR y elige cuáles aplicar.' },
    ],
  },
];

export function getPrevNext(currentPath: string) {
  const clean = currentPath.replace(/\/+$/, '') || '/';
  const idx = NAV_ITEMS.findIndex((item) => item.href === clean);
  if (idx < 0) return { prev: null, next: null };
  return {
    prev: idx > 0 ? NAV_ITEMS[idx - 1] : null,
    next: idx < NAV_ITEMS.length - 1 ? NAV_ITEMS[idx + 1] : null,
  };
}
