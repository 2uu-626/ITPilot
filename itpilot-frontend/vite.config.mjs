import { fileURLToPath } from 'node:url';
import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig(({ mode }) => {
  const rootEnv = fileURLToPath(new URL('../', import.meta.url));
  const env = loadEnv(mode, rootEnv, '');
  const proxy = { '/api': { target: 'http://127.0.0.1:' + (env.BACKEND_PORT || '8080') } };
  const host = '127.0.0.1';
  return {
    plugins: [react()],
    envDir: rootEnv,
    server: { host, port: Number(env.FRONTEND_PORT || '5173'), strictPort: true, proxy },
    preview: { host, proxy },
  };
});
