import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';

export default defineConfig(({ mode }) => {
  // Solo la dirección: lo que entra aquí queda a la vista de cualquiera que abra la página.
  // Con envPrefix 'NIVELA_' se publicaría también NIVELA_API_SECRET.
  const url = (loadEnv(mode, import.meta.dirname, 'NIVELA_').NIVELA_URL ?? '').trim().replace(/\/+$/, '');
  if (url && !/^https?:\/\/[^/]+/.test(url)) throw new Error(`NIVELA_URL debe empezar con http:// o https://: ${url}`);

  return {
    plugins: [react(), tailwindcss()],
    define: { __NIVELA_URL__: JSON.stringify(url) },
    server: {
      port: 5173,
      host: true,
    },
  };
});
