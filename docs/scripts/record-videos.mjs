import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, rmSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright-core';

const __dirname = dirname(fileURLToPath(import.meta.url));
const DOCS_DIR = resolve(__dirname, '..');
const REPO_DIR = resolve(DOCS_DIR, '..');
const WEB_DIR = join(REPO_DIR, 'web');
const OUT_DIR = join(DOCS_DIR, 'public', 'videos');
const TMP_DIR = join(DOCS_DIR, '.video-tmp');

const CHROME_PATH =
  process.env.CHROME_PATH ||
  '/home/dawnt/.cache/ms-playwright/chromium-1255/chrome-linux64/chrome';

mkdirSync(OUT_DIR, { recursive: true });
rmSync(TMP_DIR, { recursive: true, force: true });
mkdirSync(TMP_DIR, { recursive: true });

function run(cmd, args, opts = {}) {
  return new Promise((resolvePromise, reject) => {
    const p = spawn(cmd, args, { stdio: 'inherit', ...opts });
    p.on('error', reject);
    p.on('exit', (code) =>
      code === 0 ? resolvePromise() : reject(new Error(`${cmd} exited with ${code}`))
    );
  });
}

async function transcode(rawWebm, slug, posterSeek = '00:00:03') {
  const mp4 = join(OUT_DIR, `${slug}.mp4`);
  const webm = join(OUT_DIR, `${slug}.webm`);
  const poster = join(OUT_DIR, `${slug}-poster.png`);
  await run('ffmpeg', [
    '-y',
    '-loglevel',
    'error',
    '-i',
    rawWebm,
    '-c:v',
    'libvpx-vp9',
    '-crf',
    '32',
    '-b:v',
    '0',
    '-row-mt',
    '1',
    '-deadline',
    'good',
    '-cpu-used',
    '2',
    '-pix_fmt',
    'yuv420p',
    '-an',
    webm,
  ]);
  await run('ffmpeg', [
    '-y',
    '-loglevel',
    'error',
    '-i',
    rawWebm,
    '-c:v',
    'libx264',
    '-profile:v',
    'main',
    '-level',
    '4.0',
    '-preset',
    'medium',
    '-crf',
    '23',
    '-pix_fmt',
    'yuv420p',
    '-movflags',
    '+faststart',
    '-an',
    mp4,
  ]);
  await run('ffmpeg', [
    '-y',
    '-loglevel',
    'error',
    '-ss',
    posterSeek,
    '-i',
    mp4,
    '-vframes',
    '1',
    poster,
  ]);
  console.log(`  ✓ ${slug}.webm + .mp4 + poster`);
}

/** Arranca la web real de Nivela en Modo Demo (sin dominio privado) para grabarla en vivo. */
async function startDemoWebServer() {
  const port = 4193;
  // Compilamos/servimos con vite sin NIVELA_URL para garantizar 100% Modo Demo
  const child = spawn('npx', ['vite', '--port', String(port), '--strictPort'], {
    cwd: WEB_DIR,
    env: { ...process.env, NIVELA_URL: '' },
    stdio: 'ignore',
  });
  const url = `http://127.0.0.1:${port}/`;
  for (let i = 0; i < 60; i++) {
    try {
      const res = await fetch(url);
      if (res.ok) return { child, url };
    } catch {
      // esperando a Vite
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  child.kill('SIGTERM');
  throw new Error('Vite demo server did not start in time');
}

async function injectCursor(page) {
  await page.evaluate(() => {
    const dot = document.createElement('div');
    dot.id = '__demo_cursor';
    dot.style.cssText = `
      position: fixed; z-index: 99999; pointer-events: none;
      width: 24px; height: 24px; border-radius: 999px;
      border: 2.5px solid #ffffff;
      background: rgba(31, 59, 255, 0.85);
      box-shadow: 0 4px 16px rgba(10, 18, 56, 0.45);
      transform: translate(-50%, -50%) scale(1);
      transition: left 480ms cubic-bezier(0.23, 1, 0.32, 1), top 480ms cubic-bezier(0.23, 1, 0.32, 1), transform 140ms ease;
      left: -40px; top: -40px;
    `;
    document.body.appendChild(dot);

    const ring = document.createElement('div');
    ring.id = '__demo_ring';
    ring.style.cssText = `
      position: fixed; z-index: 99998; pointer-events: none;
      width: 44px; height: 44px; border-radius: 999px;
      border: 2px solid #8be0ff; opacity: 0;
      transform: translate(-50%, -50%) scale(0.5);
      left: -40px; top: -40px;
    `;
    document.body.appendChild(ring);

    window.__moveCursor = (x, y) => {
      dot.style.left = `${x}px`;
      dot.style.top = `${y}px`;
      ring.style.left = `${x}px`;
      ring.style.top = `${y}px`;
    };
    window.__clickCursor = () => {
      dot.style.transform = 'translate(-50%, -50%) scale(0.82)';
      ring.animate(
        [
          { opacity: 0.9, transform: 'translate(-50%, -50%) scale(0.55)' },
          { opacity: 0, transform: 'translate(-50%, -50%) scale(1.6)' },
        ],
        { duration: 480, easing: 'cubic-bezier(0.23, 1, 0.32, 1)' }
      );
      setTimeout(() => {
        dot.style.transform = 'translate(-50%, -50%) scale(1)';
      }, 160);
    };
  });
}

async function moveToLocator(page, locator, click = true) {
  const box = await locator.boundingBox();
  if (!box) return;
  const cx = box.x + box.width / 2;
  const cy = box.y + box.height / 2;
  await page.evaluate(([x, y]) => window.__moveCursor?.(x, y), [cx, cy]);
  await page.mouse.move(cx, cy, { steps: 14 });
  await page.waitForTimeout(540);
  if (click) {
    await page.evaluate(() => window.__clickCursor?.());
    await locator.click();
    await page.waitForTimeout(350);
  }
}

/** Video 1 (real web app): recorrido en vivo de Nivela Web PWA en Modo Demo */
async function recordWebWalkthrough(browser) {
  console.log('Grabando web-dashboard-recorrido (app web real en Modo Demo)...');
  const { child, url } = await startDemoWebServer();
  try {
    const context = await browser.newContext({
      viewport: { width: 1280, height: 800 },
      recordVideo: { dir: TMP_DIR, size: { width: 1280, height: 800 } },
      deviceScaleFactor: 1,
    });
    const page = await context.newPage();
    // Fuerza demo aunque exista web/.env en disco
    await page.addInitScript(() => {
      localStorage.removeItem('nivela.config.v1');
      localStorage.removeItem('nivela.theme');
      localStorage.setItem('nivela.hours', '6');
    });
    await page.goto(url, { waitUntil: 'networkidle' });
    // Verificación estricta: jamás grabar datos ni dominios privados
    const bodyText = await page.evaluate(() => document.body.innerText);
    const privateGuard = process.env.NIVELA_PRIVATE_GUARD;
    if (privateGuard && new RegExp(privateGuard, 'i').test(bodyText)) {
      throw new Error('Abortado: la app web no arrancó en Modo Demo');
    }
    // Dejar ver el splash screen completo trazando la "n"
    await page.waitForTimeout(2100);
    await injectCursor(page);
    await page.waitForTimeout(700);

    // 1. Cambiar rango a 3 h y luego 12 h
    const btn3h = page.getByRole('button', { name: '3 h', exact: true });
    if (await btn3h.isVisible()) await moveToLocator(page, btn3h, true);
    await page.waitForTimeout(1000);

    const btn12h = page.getByRole('button', { name: '12 h', exact: true });
    if (await btn12h.isVisible()) await moveToLocator(page, btn12h, true);
    await page.waitForTimeout(1000);

    const btn6h = page.getByRole('button', { name: '6 h', exact: true });
    if (await btn6h.isVisible()) await moveToLocator(page, btn6h, true);
    await page.waitForTimeout(900);

    // 2. Recorrer la curva con el cursor (scrubbing)
    const slider = page.getByRole('slider', { name: 'Recorrer la curva' });
    const sbox = await slider.boundingBox();
    if (sbox) {
      for (const frac of [0.28, 0.48, 0.68, 0.84]) {
        const px = sbox.x + sbox.width * frac;
        const py = sbox.y + sbox.height * 0.5;
        await page.evaluate(([x, y]) => window.__moveCursor?.(x, y), [px, py]);
        await page.mouse.move(px, py, { steps: 16 });
        await page.waitForTimeout(680);
      }
      await page.mouse.move(20, 20);
      await page.evaluate(() => window.__moveCursor?.(-40, -40));
    }

    // 3. Bajar suavemente para ver resumen TIR, métricas y AGP 24 h
    await page.evaluate(() => window.scrollTo({ top: 680, behavior: 'smooth' }));
    await page.waitForTimeout(1800);
    await page.evaluate(() => window.scrollTo({ top: 1220, behavior: 'smooth' }));
    await page.waitForTimeout(1800);
    await page.evaluate(() => window.scrollTo({ top: 0, behavior: 'smooth' }));
    await page.waitForTimeout(1100);

    // 4. Cambiar a tema oscuro (Medianoche)
    const themeBtn = page.getByRole('button', { name: /tema oscuro/i });
    if (await themeBtn.isVisible()) {
      await moveToLocator(page, themeBtn, true);
      await page.waitForTimeout(1300);
    }

    // 5. Abrir Modo Mesita
    const bedsideBtn = page.getByRole('button', { name: /Modo mesita/i });
    if (await bedsideBtn.isVisible()) {
      await moveToLocator(page, bedsideBtn, true);
      await page.waitForTimeout(1700);
    }

    const videoPath = await page.video().path();
    await context.close();
    await transcode(videoPath, 'web-dashboard-recorrido', '00:00:04');
  } finally {
    child.kill('SIGTERM');
  }
}

/**
 * Escenario animado de alta fidelidad para los flujos de la app Android (com.dawnt.nivela)
 * con paleta Pico exacta, tipografía real y cero datos privados.
 */
function buildAndroidFlowHtml(flow) {
  return `<!doctype html>
<html lang="es">
<head>
<meta charset="utf-8" />
<style>
  @font-face {
    font-family: 'Gabarito';
    src: url('file://${DOCS_DIR}/node_modules/@fontsource-variable/gabarito/files/gabarito-latin-wght-normal.woff2') format('woff2');
    font-weight: 400 900;
  }
  @font-face {
    font-family: 'Figtree';
    src: url('file://${DOCS_DIR}/node_modules/@fontsource-variable/figtree/files/figtree-latin-wght-normal.woff2') format('woff2');
    font-weight: 400 900;
  }
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    width: 1120px; height: 700px; overflow: hidden;
    font-family: 'Figtree', system-ui, sans-serif;
    background: #0a1238; color: #e6f0ff;
    display: grid; grid-template-columns: 420px 1fr;
    align-items: center; padding: 36px 56px; gap: 56px;
    background-image:
      radial-gradient(circle at 20% 20%, rgba(31, 59, 255, 0.34), transparent 55%),
      radial-gradient(circle at 86% 85%, rgba(125, 184, 255, 0.16), transparent 50%);
  }
  .font-display { font-family: 'Gabarito', system-ui, sans-serif; }
  .tnum { font-variant-numeric: tabular-nums; }

  /* Marco de teléfono fiel a Android moderno */
  .phone-wrap { display: flex; justify-content: center; align-items: center; position: relative; }
  .phone {
    width: 318px; height: 632px; border-radius: 44px;
    background: #070c24; padding: 10px;
    border: 2px solid rgba(169, 185, 230, 0.24);
    box-shadow: 0 30px 80px rgba(2, 4, 15, 0.72), 0 0 0 1px rgba(255,255,255,0.06) inset;
    position: relative;
  }
  .screen {
    width: 100%; height: 100%; border-radius: 35px; overflow: hidden;
    background: #eef2ff; color: #0c1452; position: relative;
    display: flex; flex-direction: column;
  }
  .screen.dark { background: #0a1238; color: #e6f0ff; }
  .camera {
    position: absolute; top: 10px; left: 50%; transform: translateX(-50%);
    width: 14px; height: 14px; border-radius: 999px; background: #050817; z-index: 40;
  }
  .statusbar {
    height: 34px; padding: 0 22px; display: flex; align-items: center; justify-content: space-between;
    font-size: 11px; font-weight: 700; position: relative; z-index: 30;
  }
  .stage { flex: 1; position: relative; overflow: hidden; }
  .scene {
    position: absolute; inset: 0; opacity: 0; transform: translateY(14px) scale(0.985);
    transition: opacity 420ms cubic-bezier(0.23,1,0.32,1), transform 420ms cubic-bezier(0.23,1,0.32,1);
    pointer-events: none; display: flex; flex-direction: column;
  }
  .scene.active { opacity: 1; transform: translateY(0) scale(1); pointer-events: auto; }

  .tabbar {
    height: 58px; background: #ffffff; border-top: 1px solid #cbd6fb;
    display: grid; grid-template-columns: repeat(4, 1fr); align-items: center;
    padding: 0 8px 4px;
  }
  .screen.dark .tabbar { background: #101b4f; border-top-color: #2a3e9a; }
  .tab {
    display: flex; flex-direction: column; align-items: center; gap: 3px;
    font-size: 10.5px; font-weight: 600; color: #4a5288;
  }
  .screen.dark .tab { color: #a9b9e6; }
  .tab.on { color: #1f3bff; }
  .screen.dark .tab.on { color: #7db8ff; }

  .hero-band {
    background: #1f3bff; color: #fff; padding: 14px 18px 18px;
    border-radius: 0 0 26px 26px;
  }
  .pill {
    display: inline-flex; align-items: center; justify-content: center; gap: 8px;
    border-radius: 999px; font-weight: 600; font-size: 13px; padding: 11px 16px;
  }
  .pill-white { background: #ffffff; color: #0c1452; }
  .pill-tint { background: rgba(255,255,255,0.16); color: #ffffff; }
  .pill-accent { background: #1f3bff; color: #ffffff; }
  .card {
    background: #ffffff; border-radius: 22px; padding: 14px 16px;
    border: 1px solid #cbd6fb;
  }
  .card.disabled { opacity: 0.56; background: #f4f6ff; }
  .sheet {
    position: absolute; left: 0; right: 0; bottom: 0;
    background: #ffffff; color: #0c1452; border-radius: 28px 28px 0 0;
    padding: 16px 18px 20px; box-shadow: 0 -18px 40px rgba(10,18,56,0.34);
    transform: translateY(100%); transition: transform 440ms cubic-bezier(0.23,1,0.32,1);
    z-index: 25;
  }
  .sheet.open { transform: translateY(0); }
  .handle { width: 38px; height: 4px; border-radius: 999px; background: #cbd6fb; margin: 0 auto 12px; }

  .toggle {
    width: 44px; height: 26px; border-radius: 999px; background: #7f8abd;
    position: relative; transition: background 240ms ease; flex-shrink: 0;
  }
  .toggle::after {
    content: ''; position: absolute; top: 3px; left: 3px;
    width: 20px; height: 20px; border-radius: 999px; background: #fff;
    transition: transform 240ms cubic-bezier(0.23,1,0.32,1);
  }
  .toggle.on { background: #1f3bff; }
  .toggle.on::after { transform: translateX(18px); }

  /* Onda de toque sobre el teléfono */
  .tap {
    position: absolute; width: 42px; height: 42px; border-radius: 999px;
    border: 3px solid #8be0ff; background: rgba(139, 224, 255, 0.25);
    transform: translate(-50%, -50%) scale(0.4); opacity: 0;
    pointer-events: none; z-index: 60;
  }
  @keyframes tapPulse {
    0% { opacity: 0.95; transform: translate(-50%, -50%) scale(0.45); }
    100% { opacity: 0; transform: translate(-50%, -50%) scale(1.65); }
  }
  .tap.fire { animation: tapPulse 560ms cubic-bezier(0.23,1,0.32,1); }

  @keyframes readingPing {
    0% { opacity: 0.65; transform: scale(1); }
    100% { opacity: 0; transform: scale(3); }
  }
  .dot-ping {
    transform-box: fill-box; transform-origin: center;
    animation: readingPing 1.2s cubic-bezier(0.23,1,0.32,1) infinite;
  }
  @keyframes scanLine {
    0%, 100% { transform: translateY(0); }
    50% { transform: translateY(88px); }
  }
  .scanbar { animation: scanLine 1.6s ease-in-out infinite; }

  /* Columna derecha: explicación sincronizada por pasos */
  .side { display: flex; flex-direction: column; gap: 22px; }
  .badge {
    display: inline-flex; align-items: center; gap: 8px; align-self: flex-start;
    padding: 6px 14px; border-radius: 999px;
    background: rgba(125, 184, 255, 0.16); color: #7db8ff;
    font-size: 13px; font-weight: 700; letter-spacing: 0.02em;
  }
  .side h1 {
    font-family: 'Gabarito', system-ui, sans-serif;
    font-size: 40px; line-height: 1.06; letter-spacing: -0.03em; color: #ffffff;
  }
  .side p.lead { font-size: 16.5px; line-height: 1.5; color: #a9b9e6; max-width: 520px; }
  .steps { display: flex; flex-direction: column; gap: 12px; margin-top: 6px; }
  .step-item {
    display: grid; grid-template-columns: 34px 1fr; gap: 14px; align-items: start;
    padding: 14px 16px; border-radius: 20px;
    background: rgba(16, 27, 79, 0.55); border: 1px solid rgba(42, 62, 154, 0.45);
    opacity: 0.48; transform: translateX(0);
    transition: all 360ms cubic-bezier(0.23,1,0.32,1);
  }
  .step-item.active {
    opacity: 1; background: rgba(31, 59, 255, 0.24);
    border-color: #7db8ff; transform: translateX(6px);
  }
  .step-item.done { opacity: 0.78; }
  .step-num {
    width: 34px; height: 34px; border-radius: 999px;
    display: grid; place-items: center; font-weight: 700; font-size: 14px;
    background: rgba(125, 184, 255, 0.16); color: #7db8ff;
  }
  .step-item.active .step-num { background: #7db8ff; color: #0a1238; }
  .step-title { font-weight: 700; font-size: 16px; color: #ffffff; margin-bottom: 3px; }
  .step-desc { font-size: 13.5px; line-height: 1.45; color: #a9b9e6; }

  .qr-grid {
    width: 112px; height: 112px; padding: 8px; background: #fff; border-radius: 14px;
    border: 1px solid #cbd6fb; display: grid; grid-template-columns: repeat(9, 1fr); gap: 2px;
  }
  .qr-grid span { border-radius: 1.5px; }
</style>
</head>
<body>
  <div class="phone-wrap">
    <div class="phone">
      <div class="camera"></div>
      <div id="tap" class="tap"></div>
      <div id="screen" class="screen">
        <div class="statusbar">
          <span class="tnum">12:30</span>
          <span style="display:flex;gap:6px;align-items:center">
            <span style="width:7px;height:7px;border-radius:99px;background:currentColor;opacity:.75"></span>
            <span>5G · 92%</span>
          </span>
        </div>
        <div id="stage" class="stage"></div>
        <div id="tabbar" class="tabbar">
          <div class="tab on" data-tab="hoy"><span>●</span><span>Hoy</span></div>
          <div class="tab" data-tab="historial"><span>◔</span><span>Historial</span></div>
          <div class="tab" data-tab="sensor"><span>◎</span><span>Sensor</span></div>
          <div class="tab" data-tab="hogar"><span>⌂</span><span>Hogar</span></div>
        </div>
      </div>
    </div>
  </div>
  <div class="side">
    <span class="badge">${flow.badge}</span>
    <h1>${flow.title}</h1>
    <p class="lead">${flow.lead}</p>
    <div class="steps">
      ${flow.steps
        .map(
          (s, i) => `
        <div class="step-item${i === 0 ? ' active' : ''}" data-step="${i}">
          <div class="step-num">${i + 1}</div>
          <div>
            <div class="step-title">${s.title}</div>
            <div class="step-desc">${s.desc}</div>
          </div>
        </div>`
        )
        .join('')}
    </div>
  </div>
  <script>
    window.setStep = (idx) => {
      document.querySelectorAll('.step-item').forEach((el, i) => {
        el.classList.toggle('active', i === idx);
        el.classList.toggle('done', i < idx);
      });
    };
    window.setTab = (name) => {
      document.querySelectorAll('.tab').forEach((el) => {
        el.classList.toggle('on', el.dataset.tab === name);
      });
    };
    window.fireTap = (x, y) => {
      const t = document.getElementById('tap');
      t.style.left = x + 'px';
      t.style.top = y + 'px';
      t.classList.remove('fire');
      void t.offsetWidth;
      t.classList.add('fire');
    };
  </script>
</body>
</html>`;
}

function qrSvgHtml() {
  const pattern = [
    1,1,1,0,1,0,1,1,1,
    1,0,1,1,0,1,1,0,1,
    1,1,1,0,1,1,1,1,1,
    0,1,0,1,1,0,0,1,0,
    1,0,1,1,0,1,1,0,1,
    0,1,1,0,1,0,0,1,1,
    1,1,1,0,1,1,1,0,1,
    1,0,1,1,0,0,1,1,0,
    1,1,1,1,1,0,1,0,1,
  ];
  return `<div class="qr-grid">${pattern
    .map((v) => `<span style="background:${v ? '#0c1452' : 'transparent'}"></span>`)
    .join('')}</div>`;
}

async function recordScenario(browser, slug, flow, scriptFn, posterSeek = '00:00:05') {
  console.log(`Grabando ${slug}...`);
  const context = await browser.newContext({
    viewport: { width: 1120, height: 700 },
    recordVideo: { dir: TMP_DIR, size: { width: 1120, height: 700 } },
  });
  const page = await context.newPage();
  await page.setContent(buildAndroidFlowHtml(flow), { waitUntil: 'load' });
  await scriptFn(page);
  const videoPath = await page.video().path();
  await context.close();
  await transcode(videoPath, slug, posterSeek);
}

async function recordAndroidFlows(browser) {
  // 1. Onboarding sensor-primero
  await recordScenario(
    browser,
    'app-sensor-onboarding',
    {
      badge: 'Recorrido 01 · App Android',
      title: 'Conecta tu primer sensor',
      lead: 'Nivela arranca buscando tu sensor primero. Sin URLs obligatorias ni menús ocultos.',
      steps: [
        {
          title: 'Empieza por tu sensor',
          desc: 'Toca «Emparejar sensor» en la pantalla de bienvenida (o conecta tu servidor después).',
        },
        {
          title: 'Detección automática Bluetooth',
          desc: 'Busca sensores AiDEX X / LinX cercanos al instante y ofrece NFC o QR para Libre, Dexcom y Sibionics.',
        },
        {
          title: 'Curva en vivo con predicción a 30 min',
          desc: 'Recibes lecturas en segundos, con banda de predicción punteada y rango persistente (3 h, 6 h, 12 h).',
        },
      ],
    },
    async (page) => {
      await page.evaluate(() => {
        document.getElementById('stage').innerHTML = `
          <div id="s0" class="scene active">
            <div class="hero-band" style="flex:1;border-radius:0;display:flex;flex-direction:column;justify-content:center;gap:14px;padding:24px 20px;">
              <div class="font-display" style="font-size:28px;font-weight:700;line-height:1.1">Esperando tu sensor</div>
              <p style="font-size:13.5px;color:#d6e0ff;line-height:1.45">Empareja tu sensor por Bluetooth o NFC para ver tu glucosa aquí.</p>
              <div class="pill pill-white" style="margin-top:8px">◎ &nbsp;Emparejar sensor</div>
              <div class="pill pill-tint">⌂ &nbsp;Conectar mi servidor</div>
            </div>
          </div>
          <div id="s1" class="scene" style="padding:14px;gap:10px;background:#eef2ff;">
            <div style="font-weight:700;font-size:17px" class="font-display">Emparejar sensor</div>
            <div class="card" style="display:flex;flex-direction:column;gap:10px">
              <div style="display:flex;align-items:center;justify-content:space-between">
                <span style="font-size:12.5px;font-weight:700;color:#1f3bff">Buscando por Bluetooth…</span>
                <span style="width:9px;height:9px;border-radius:99px;background:#1f3bff"></span>
              </div>
              <div id="found-sensor" style="opacity:0;transform:translateY(8px);transition:all 360ms ease;padding:11px 12px;border-radius:14px;background:#dde5ff;display:flex;justify-content:space-between;align-items:center">
                <div>
                  <div style="font-weight:700;font-size:13.5px">AiDEX X-22000DEMO1</div>
                  <div style="font-size:11px;color:#4a5288">Señal fuerte · -54 dBm</div>
                </div>
                <span class="pill pill-accent" style="padding:6px 12px;font-size:11.5px">Conectar</span>
              </div>
            </div>
            <div class="card" style="font-size:12px;color:#4a5288;display:flex;flex-direction:column;gap:6px">
              <div style="font-weight:700;color:#0c1452">Otros sensores compatibles</div>
              <div>• FreeStyle Libre 2 / 3 — acercar por NFC</div>
              <div>• Dexcom G7 / ONE+ — código o QR</div>
              <div>• Sibionics / Accu-Chek — escanear QR</div>
            </div>
          </div>
          <div id="s2" class="scene" style="background:#eef2ff;">
            <div class="hero-band">
              <div style="display:flex;align-items:center;gap:6px;font-size:11.5px;color:#d6e0ff;margin-bottom:6px">
                <span style="width:8px;height:8px;border-radius:99px;background:#ff453a"></span> En vivo · ahora mismo
              </div>
              <div style="display:flex;align-items:flex-end;gap:10px">
                <span class="font-display tnum" style="font-size:66px;font-weight:700;line-height:0.86">118</span>
                <div style="padding-bottom:4px">
                  <div style="font-weight:700;font-size:14px">→ En rango</div>
                  <div style="font-size:11.5px;color:#d6e0ff">+2 mg/dL · AiDEX X</div>
                </div>
              </div>
              <div style="display:grid;grid-template-columns:repeat(6,1fr);gap:2px;background:rgba(255,255,255,0.14);padding:3px;border-radius:12px;margin-top:12px;font-size:11px;font-weight:700;text-align:center">
                <span style="padding:5px 0">1h</span>
                <span id="p3" style="padding:5px 0;border-radius:9px">3h</span>
                <span id="p6" style="padding:5px 0;border-radius:9px;background:#fff;color:#0c1452">6h</span>
                <span style="padding:5px 0">12h</span>
                <span style="padding:5px 0">24h</span>
                <span style="padding:5px 0">3d</span>
              </div>
              <svg viewBox="0 0 264 118" style="width:100%;height:118px;margin-top:8px;overflow:visible">
                <rect x="0" y="26" width="264" height="58" fill="#fff" fill-opacity="0.08" rx="6" />
                <line x1="0" y1="26" x2="264" y2="26" stroke="#fff" stroke-opacity="0.45" stroke-dasharray="2 5" />
                <line x1="0" y1="84" x2="264" y2="84" stroke="#fff" stroke-opacity="0.45" stroke-dasharray="2 5" />
                <path d="M 192 52 C 216 47, 236 41, 256 35 L 256 64 C 236 60, 216 57, 192 52 Z" fill="#fff" fill-opacity="0.16" />
                <path d="M 192 52 C 216 50, 236 48, 256 47" fill="none" stroke="#ffffff" stroke-width="3.2" stroke-linecap="round" stroke-dasharray="0.5 7" />
                <path d="M 6 66 C 42 54, 72 40, 108 46 C 142 52, 166 56, 192 52" fill="none" stroke="#ffffff" stroke-width="4.5" stroke-linecap="round" />
                <g transform="translate(192 52)">
                  <circle class="dot-ping" cx="0" cy="0" r="7" fill="#ffffff" />
                  <circle cx="0" cy="0" r="7" fill="#ffffff" />
                </g>
              </svg>
              <div style="font-size:11px;color:#d6e0ff;margin-top:2px">Punteado: cerca de 122 mg/dL en 30 min, estimado</div>
            </div>
            <div style="padding:12px 14px;display:grid;grid-template-columns:1fr 1fr;gap:8px">
              <div class="card"><div style="font-size:11px;color:#4a5288">En rango</div><div class="font-display tnum" style="font-size:24px;font-weight:700;color:#17805a">88 %</div></div>
              <div class="card"><div style="font-size:11px;color:#4a5288">Promedio</div><div class="font-display tnum" style="font-size:24px;font-weight:700">116</div></div>
            </div>
          </div>
        `;
      });
      await page.waitForTimeout(1600);
      await page.evaluate(() => window.fireTap(158, 344));
      await page.waitForTimeout(550);

      // Paso 2
      await page.evaluate(() => {
        document.getElementById('s0').classList.remove('active');
        document.getElementById('s1').classList.add('active');
        window.setStep(1);
      });
      await page.waitForTimeout(1100);
      await page.evaluate(() => {
        const el = document.getElementById('found-sensor');
        el.style.opacity = '1';
        el.style.transform = 'translateY(0)';
      });
      await page.waitForTimeout(1400);
      await page.evaluate(() => window.fireTap(236, 178));
      await page.waitForTimeout(550);

      // Paso 3
      await page.evaluate(() => {
        document.getElementById('s1').classList.remove('active');
        document.getElementById('s2').classList.add('active');
        window.setStep(2);
      });
      await page.waitForTimeout(1600);
      // Cambiar rango a 3h para mostrar persistencia
      await page.evaluate(() => {
        window.fireTap(92, 200);
        document.getElementById('p6').style.background = 'transparent';
        document.getElementById('p6').style.color = '#ffffff';
        document.getElementById('p3').style.background = '#ffffff';
        document.getElementById('p3').style.color = '#0c1452';
      });
      await page.waitForTimeout(2300);
    },
    '00:00:06'
  );

  // 2. Servidor embebido sin homelab
  await recordScenario(
    browser,
    'app-servidor-embebido',
    {
      badge: 'Recorrido 02 · Sin servidor propio',
      title: 'Activa el servidor embebido',
      lead: '¿No tienes servidor en casa? El propio teléfono abre un servidor Rust en tu Wi-Fi con QR y visor web.',
      steps: [
        {
          title: 'Revisa tu fuente de verdad en Hogar',
          desc: 'La tarjeta superior siempre te dice dónde viven tus datos («Solo en este teléfono»).',
        },
        {
          title: 'Enciende el servidor local (:17580)',
          desc: 'Al activarlo, la app bloquea «Conectar a un servidor» con explicación clara y genera un QR + clave.',
        },
        {
          title: 'Escanea o abre en el navegador',
          desc: 'Otro teléfono escanea el QR en un paso, o cualquier laptop abre http://<ip>:17580 en tu Wi-Fi.',
        },
      ],
    },
    async (page) => {
      const qr = qrSvgHtml();
      await page.evaluate((qrHtml) => {
        window.setTab('hogar');
        document.getElementById('stage').innerHTML = `
          <div class="scene active" style="padding:14px;gap:10px;background:#eef2ff;overflow:hidden">
            <div class="font-display" style="font-size:22px;font-weight:700">Hogar</div>
            <div id="status-card" class="card" style="background:#1f3bff;color:#fff;border-color:transparent;transition:all 360ms ease">
              <div style="font-size:11px;opacity:.85;font-weight:600">Fuente de verdad</div>
              <div id="status-title" class="font-display" style="font-size:18px;font-weight:700;margin-top:2px">Solo en este teléfono</div>
              <div id="status-sub" style="font-size:11.5px;color:#d6e0ff;margin-top:2px">Tus lecturas se guardan aquí sin depender de ningún servidor.</div>
            </div>
            <div id="server-card" class="card" style="transition:opacity 300ms ease">
              <div style="font-weight:700;font-size:13.5px">Conectar a un servidor</div>
              <div id="server-note" style="font-size:11.5px;color:#4a5288;margin-top:2px">Vincula con QR o dirección de tu servidor Nivela.</div>
            </div>
            <div class="card" style="display:flex;flex-direction:column;gap:10px">
              <div style="display:flex;align-items:center;justify-content:space-between;gap:10px">
                <div>
                  <div style="font-weight:700;font-size:13.5px">Servidor en este teléfono</div>
                  <div style="font-size:11.5px;color:#4a5288">Comparte tu glucosa en tu Wi-Fi (:17580)</div>
                </div>
                <div id="emb-toggle" class="toggle"></div>
              </div>
              <div id="emb-qr" style="display:none;flex-direction:column;align-items:center;gap:8px;padding-top:8px;border-top:1px solid #cbd6fb">
                ${qrHtml}
                <div class="tnum" style="font-size:11.5px;font-weight:700;color:#1f3bff">http://192.168.1.34:17580</div>
                <div class="tnum" style="font-size:11px;color:#4a5288">Clave: k9p4x2m7v8q3 · QR nivela://connect</div>
              </div>
            </div>
          </div>
          <div id="browser-sheet" class="sheet">
            <div class="handle"></div>
            <div style="font-size:11px;font-weight:700;color:#1f3bff;margin-bottom:4px">Visor web en vivo · http://192.168.1.34:17580</div>
            <div style="background:#0a1238;color:#e6f0ff;border-radius:18px;padding:14px">
              <div style="display:flex;justify-content:space-between;align-items:baseline">
                <span class="font-display tnum" style="font-size:40px;font-weight:700">118 <span style="font-size:14px;color:#a9b9e6">mg/dL →</span></span>
                <span style="font-size:11px;color:#4bd3a0;font-weight:700">● En vivo</span>
              </div>
              <div style="font-size:11.5px;color:#a9b9e6;margin-top:6px">88 % en rango · Promedio 116 · 6 h</div>
            </div>
          </div>
        `;
      }, qr);
      await page.waitForTimeout(1900);
      await page.evaluate(() => window.fireTap(258, 304));
      await page.waitForTimeout(420);

      // Paso 2: activar servidor embebido
      await page.evaluate(() => {
        window.setStep(1);
        document.getElementById('emb-toggle').classList.add('on');
        document.getElementById('status-title').textContent = 'Este teléfono es tu servidor';
        document.getElementById('status-sub').textContent = 'Respondiendo en tu Wi-Fi en el puerto 17580.';
        document.getElementById('server-card').classList.add('disabled');
        document.getElementById('server-note').textContent = 'Desactivado mientras el servidor de este teléfono esté encendido.';
        document.getElementById('emb-qr').style.display = 'flex';
      });
      await page.waitForTimeout(3000);

      // Paso 3: vista previa de visor web / otro teléfono
      await page.evaluate(() => {
        window.setStep(2);
        document.getElementById('browser-sheet').classList.add('open');
      });
      await page.waitForTimeout(2600);
    },
    '00:00:04'
  );

  // 3. Vincular con servidor propio por QR
  await recordScenario(
    browser,
    'app-vincular-homelab',
    {
      badge: 'Recorrido 03 · Con servidor propio',
      title: 'Vincula tu teléfono en un escaneo',
      lead: 'Sin escribir URLs ni secretos largos: genera un QR de un solo uso desde la web y escanéalo en la app.',
      steps: [
        {
          title: 'Genera el QR en Nivela Web',
          desc: 'Solo el admin con NIVELA_API_SECRET puede crear códigos de 5 min y un solo uso.',
        },
        {
          title: 'Escanea desde Hogar en la app',
          desc: 'La app canjea el código por un token propio (rol phone) que puede leer y subir datos, sin permisos de admin.',
        },
        {
          title: 'Sincronización automática y modo limpio',
          desc: 'Tu estado pasa a «Tu sensor → nivela.example.com» y el servidor embebido se desactiva solo.',
        },
      ],
    },
    async (page) => {
      const qr = qrSvgHtml();
      await page.evaluate((qrHtml) => {
        window.setTab('hogar');
        document.getElementById('stage').innerHTML = `
          <div id="h0" class="scene active" style="padding:14px;gap:10px;background:#0a1238;color:#e6f0ff">
            <div style="font-size:11px;color:#7db8ff;font-weight:700">Nivela Web · Configuración</div>
            <div class="font-display" style="font-size:20px;font-weight:700">Conectar teléfono</div>
            <div style="background:#101b4f;border:1px solid #2a3e9a;border-radius:20px;padding:14px;display:flex;flex-direction:column;align-items:center;gap:10px">
              ${qrHtml}
              <div class="tnum" style="font-size:20px;font-weight:700;letter-spacing:0.12em">ES5-XPY</div>
              <div style="font-size:11px;color:#a9b9e6;text-align:center">Caduca en 5 min · Un solo uso · Rol: Teléfono</div>
            </div>
            <div style="font-size:11.5px;color:#a9b9e6;line-height:1.45">Solo tú (con tu secreto de servidor) puedes invitar teléfonos nuevos o nodos Mesh.</div>
          </div>
          <div id="h1" class="scene" style="padding:14px;gap:12px;background:#070c24;color:#fff;justify-content:center;align-items:center">
            <div style="font-weight:700;font-size:15px">Escanear QR del servidor</div>
            <div style="width:170px;height:170px;border-radius:24px;border:3px solid #7db8ff;position:relative;overflow:hidden;display:grid;place-items:center;background:rgba(16,27,79,0.55)">
              ${qrHtml}
              <div class="scanbar" style="position:absolute;top:24px;left:12px;right:12px;height:3px;background:#4bd3a0;box-shadow:0 0 12px #4bd3a0"></div>
            </div>
            <div style="font-size:12px;color:#4bd3a0;font-weight:700">✓ Código ES5-XPY canjeado</div>
          </div>
          <div id="h2" class="scene" style="padding:14px;gap:10px;background:#eef2ff">
            <div class="font-display" style="font-size:22px;font-weight:700">Hogar</div>
            <div class="card" style="background:#17805a;color:#fff;border-color:transparent">
              <div style="font-size:11px;opacity:.88;font-weight:600">Fuente de verdad</div>
              <div class="font-display" style="font-size:17px;font-weight:700;margin-top:2px">Tu sensor → nivela.example.com</div>
              <div style="font-size:11.5px;opacity:.92;margin-top:2px">Conectado · subiendo lecturas en tiempo real</div>
            </div>
            <div class="card">
              <div style="display:flex;justify-content:space-between;align-items:center">
                <div>
                  <div style="font-weight:700;font-size:13.5px">Servidor conectado</div>
                  <div style="font-size:11.5px;color:#4a5288">nivela.example.com</div>
                </div>
                <span style="font-size:12px;font-weight:700;color:#1f3bff">Cambiar</span>
              </div>
            </div>
            <div class="card disabled">
              <div style="display:flex;justify-content:space-between;align-items:center">
                <div>
                  <div style="font-weight:700;font-size:13.5px">Servidor en este teléfono</div>
                  <div style="font-size:11px;color:#4a5288;margin-top:2px">No hace falta mientras estés conectado a nivela.example.com.</div>
                </div>
                <div class="toggle"></div>
              </div>
            </div>
          </div>
        `;
      }, qr);
      await page.waitForTimeout(2300);

      await page.evaluate(() => {
        document.getElementById('h0').classList.remove('active');
        document.getElementById('h1').classList.add('active');
        window.setStep(1);
      });
      await page.waitForTimeout(2400);

      await page.evaluate(() => {
        document.getElementById('h1').classList.remove('active');
        document.getElementById('h2').classList.add('active');
        window.setStep(2);
      });
      await page.waitForTimeout(2800);
    },
    '00:00:06'
  );

  // 4. Alarmas DND + Alimentos con OCR diff
  await recordScenario(
    browser,
    'app-alarmas-alimentos',
    {
      badge: 'Recorrido 04 · Uso diario',
      title: 'Alarmas seguras y alimentos con OCR',
      lead: 'Rompe el modo silencio cuando tu glucosa lo necesita y registra carbohidratos escaneando etiquetas.',
      steps: [
        {
          title: 'Alarmas que sí te despiertan',
          desc: 'Activa alerta urgente, predicción a 30 min, saltar No Molestar (DND) y abrir la app al sonar.',
        },
        {
          title: 'Catálogo offline por país + etiqueta con cámara',
          desc: 'Busca alimentos locales o toma foto a la tabla nutrimental sin salir de tu teléfono.',
        },
        {
          title: 'Revisión clara con Diff visual',
          desc: 'Al actualizar un alimento existente, ves exactamente qué cambió y eliges qué valores guardar.',
        },
      ],
    },
    async (page) => {
      await page.evaluate(() => {
        document.getElementById('stage').innerHTML = `
          <div id="a0" class="scene active" style="padding:14px;gap:10px;background:#eef2ff">
            <div class="font-display" style="font-size:20px;font-weight:700">Alarmas</div>
            <div class="card" style="display:flex;flex-direction:column;gap:11px">
              <div style="display:flex;justify-content:space-between;align-items:center">
                <div><div style="font-weight:700;font-size:13px">Baja urgente (&lt; 55)</div><div style="font-size:11px;color:#4a5288">Ignora No Molestar</div></div>
                <div class="toggle on"></div>
              </div>
              <div style="display:flex;justify-content:space-between;align-items:center">
                <div><div style="font-weight:700;font-size:13px">Baja en camino (30 min)</div><div style="font-size:11px;color:#4a5288">Según tendencia actual</div></div>
                <div id="t-forecast" class="toggle"></div>
              </div>
              <div style="display:flex;justify-content:space-between;align-items:center">
                <div><div style="font-weight:700;font-size:13px">Abrir app al sonar</div><div style="font-size:11px;color:#4a5288">Muestra la curva al instante</div></div>
                <div id="t-open" class="toggle"></div>
              </div>
            </div>
            <div class="card" style="background:#ffcb66;color:#0c1452;border-color:transparent">
              <div style="font-weight:700;font-size:12.5px">Tono: Pico · Vibrar primero</div>
              <div style="font-size:11px;opacity:.85">Voz alta opcional mientras suena la alarma.</div>
            </div>
          </div>
          <div id="a1" class="scene" style="padding:14px;gap:10px;background:#eef2ff">
            <div class="font-display" style="font-size:20px;font-weight:700">Base de alimentos</div>
            <div class="card" style="padding:10px 12px;font-size:12.5px;color:#4a5288">🔍 &nbsp;Yogurt griego natural…</div>
            <div class="card" style="display:flex;justify-content:space-between;align-items:center">
              <div><div style="font-weight:700;font-size:13px">Yogurt griego sin azúcar</div><div style="font-size:11px;color:#4a5288">Catálogo MX · 100 g</div></div>
              <span class="tnum" style="font-weight:700;color:#7a2fd0;font-size:13px">6 g CH</span>
            </div>
            <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:4px">
              <div class="pill pill-accent" style="font-size:12px">⊞ Código de barras</div>
              <div class="pill" style="background:#dde5ff;color:#0c1452;font-size:12px">📷 Foto tabla OCR</div>
            </div>
          </div>
          <div id="a2" class="scene" style="padding:14px;gap:10px;background:#eef2ff">
            <div class="font-display" style="font-size:19px;font-weight:700">Revisar cambios (OCR)</div>
            <div style="font-size:11.5px;color:#4a5288">Yogurt griego · marca los valores a actualizar</div>
            <div class="card" style="display:flex;flex-direction:column;gap:9px;font-size:12px">
              <div style="display:flex;justify-content:space-between;align-items:center">
                <span>☑ Carbohidratos</span>
                <span class="tnum"><s style="color:#4a5288">6 g</s> → <strong style="color:#17805a">4.5 g</strong></span>
              </div>
              <div style="display:flex;justify-content:space-between;align-items:center">
                <span>☑ Proteínas</span>
                <span class="tnum"><s style="color:#4a5288">9 g</s> → <strong style="color:#17805a">10 g</strong></span>
              </div>
              <div style="display:flex;justify-content:space-between;align-items:center">
                <span>☑ Azúcares</span>
                <span class="tnum"><s style="color:#4a5288">4 g</s> → <strong style="color:#17805a">3.2 g</strong></span>
              </div>
            </div>
            <div class="pill pill-accent" style="margin-top:auto">Aplicar cambios seleccionados</div>
          </div>
        `;
      });
      await page.waitForTimeout(1100);
      await page.evaluate(() => {
        window.fireTap(258, 178);
        document.getElementById('t-forecast').classList.add('on');
      });
      await page.waitForTimeout(900);
      await page.evaluate(() => {
        window.fireTap(258, 226);
        document.getElementById('t-open').classList.add('on');
      });
      await page.waitForTimeout(1400);

      await page.evaluate(() => {
        document.getElementById('a0').classList.remove('active');
        document.getElementById('a1').classList.add('active');
        window.setStep(1);
      });
      await page.waitForTimeout(1800);
      await page.evaluate(() => window.fireTap(226, 240));
      await page.waitForTimeout(550);

      await page.evaluate(() => {
        document.getElementById('a1').classList.remove('active');
        document.getElementById('a2').classList.add('active');
        window.setStep(2);
      });
      await page.waitForTimeout(2600);
    },
    '00:00:06'
  );
}

async function main() {
  if (!existsSync(CHROME_PATH)) {
    throw new Error(`Chromium not found at ${CHROME_PATH}`);
  }
  const browser = await chromium.launch({
    executablePath: CHROME_PATH,
    headless: true,
    args: ['--no-sandbox', '--disable-gpu-sandbox'],
  });
  try {
    await recordWebWalkthrough(browser);
    await recordAndroidFlows(browser);
  } finally {
    await browser.close();
    rmSync(TMP_DIR, { recursive: true, force: true });
  }
  console.log('\nTodos los videos grabados en docs/public/videos/');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
