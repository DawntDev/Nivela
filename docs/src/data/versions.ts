import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

/**
 * Las versiones se leen del código al compilar: así la documentación nunca se queda atrás.
 * `astro dev` y `astro build` se ejecutan siempre desde docs/.
 */
const read = (path: string) => readFileSync(resolve(process.cwd(), '..', path), 'utf8');

function find(path: string, pattern: RegExp): string {
  const value = read(path).match(pattern)?.[1];
  if (!value) throw new Error(`No se encontró la versión en ${path}`);
  return value;
}

const cargo = (path: string) => find(path, /^version\s*=\s*"([^"]+)"/m);

/** La última versión publicada, o '' si no hay: el código puede ir por delante y sus descargas aún no existir. */
function released(prefix: string): string {
  try {
    const tags = execFileSync('git', ['tag', '--list', `${prefix}*`, '--sort=-v:refname'], { encoding: 'utf8' });
    return tags.split('\n')[0].replace(prefix, '');
  } catch {
    return '';
  }
}
const mesh = released('mesh-v') || cargo('mesh/Cargo.toml');
const app = released('app-v');

/** El docker-compose.yml del repositorio, para explicarlo tal como es. */
export const COMPOSE = read('docker-compose.yml').trimEnd();

export const REPO = 'https://github.com/DawntDev/Nivela';
/** Archivos sueltos de la rama principal, para descargarlos sin clonar. */
export const RAW = 'https://raw.githubusercontent.com/DawntDev/Nivela/master';

export const VERSIONS = {
  app: app || find('app/phone/build.gradle', /^\s*versionName\s+'([^']+)'/m),
  mesh,
  meshTag: `mesh-v${mesh}`,
  server: cargo('back/Cargo.toml'),
};

/** '' mientras no haya ninguna versión de la app publicada. */
export const APP_RELEASE = app && `${REPO}/releases/tag/app-v${app}`;
export const appFile = (name: string) => `${REPO}/releases/download/app-v${app}/${name}`;

export const MESH_RELEASE = `${REPO}/releases/tag/${VERSIONS.meshTag}`;
export const meshFile = (name: string) => `${REPO}/releases/download/${VERSIONS.meshTag}/${name}`;
