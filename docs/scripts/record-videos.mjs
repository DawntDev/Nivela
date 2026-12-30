import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, rmSync } from 'node:fs';
import { homedir } from 'node:os';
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
  join(homedir(), '.cache/ms-playwright/chromium-1255/chrome-linux64/chrome');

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

/** Recorre la web real en Modo Demo. */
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
  } finally {
    await browser.close();
    rmSync(TMP_DIR, { recursive: true, force: true });
  }
  console.log('\nListo. Los videos de la app se graban con scripts/app-demo/');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
