import { defineConfig } from 'astro/config';
import react from '@astrojs/react';
import tailwindcss from '@tailwindcss/vite';
import { readdir, readFile, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const rawBase = (process.env.DOCS_BASE ?? '/').replace(/\/+$/, '');
const base = rawBase || '/';

/**
 * Prefija enlaces y recursos raíz (`/empezar`, `/landing/...`, `/videos/...`) en los HTML
 * compilados cuando la documentación se publica bajo un subdirectorio (p. ej. GitHub Pages `/Nivela`).
 */
function prefixHtmlBase() {
  return {
    name: 'nivela-prefix-html-base',
    hooks: {
      'astro:build:done': async ({ dir }) => {
        if (base === '/') return;
        const root = fileURLToPath(dir);
        const prefix = base;
        const escaped = prefix.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
        const attrRe = new RegExp(
          `(\\b(?:href|src|poster|data-nav-link)=["'])(/(?!/(?!$)|${escaped.slice(1)}(?:/|$|#|["'])))`,
          'g',
        );
        const walk = async (folder) => {
          const entries = await readdir(folder, { withFileTypes: true });
          for (const entry of entries) {
            const full = path.join(folder, entry.name);
            if (entry.isDirectory()) {
              await walk(full);
            } else if (entry.name.endsWith('.html')) {
              const html = await readFile(full, 'utf8');
              const next = html.replace(attrRe, `$1${prefix}$2`);
              if (next !== html) await writeFile(full, next, 'utf8');
            }
          }
        };
        await walk(root);
      },
    },
  };
}

export default defineConfig({
  site: 'https://dawntdev.github.io',
  base,
  // Desde Astro 7 el valor por defecto quita los espacios entre palabras y etiquetas: «ejecuta<code>git…»
  compressHTML: true,
  integrations: [react(), prefixHtmlBase()],
  vite: {
    plugins: [tailwindcss()],
    optimizeDeps: {
      include: ['react', 'react-dom', 'motion/react'],
    },
  },
});
