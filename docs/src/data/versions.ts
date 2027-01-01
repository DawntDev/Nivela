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

/** La última Mesh publicada: Cargo.toml puede ir por delante y sus descargas aún no existir. */
function releasedMesh(): string {
  try {
    const tags = execFileSync('git', ['tag', '--list', 'mesh-v*', '--sort=-v:refname'], { encoding: 'utf8' });
    const latest = tags.split('\n')[0].replace('mesh-v', '');
    if (latest) return latest;
  } catch {}
  return cargo('mesh/Cargo.toml');
}
const mesh = releasedMesh();

/** El docker-compose.yml del repositorio, para explicarlo tal como es. */
export const COMPOSE = read('docker-compose.yml').trimEnd();

export const REPO = 'https://github.com/DawntDev/Nivela';
/** Archivos sueltos de la rama principal, para descargarlos sin clonar. */
export const RAW = 'https://raw.githubusercontent.com/DawntDev/Nivela/master';

export const VERSIONS = {
  app: find('app/Common/build.gradle', /^\s*versionName\s+'([^']+)'/m),
  mesh,
  meshTag: `mesh-v${mesh}`,
  server: cargo('back/Cargo.toml'),
};

/** Las versiones de la Mesh hasta la 0.2.5 no traen el programa del ESP32. */
export const ESP32_RELEASED = mesh.localeCompare('0.2.5', undefined, { numeric: true }) > 0;

export const MESH_RELEASE = `${REPO}/releases/tag/${VERSIONS.meshTag}`;
export const meshFile = (name: string) => `${REPO}/releases/download/${VERSIONS.meshTag}/${name}`;
