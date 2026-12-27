/// <reference types="vitest" />
import { fileURLToPath, URL } from 'node:url';
import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

// The dev server proxies /api to the Spring Boot backend so the SPA and the
// REST API share one origin during development, matching the single-origin
// production deployment. VITE_API_TARGET overrides the default
// http://localhost:8080 (for example http://host.docker.internal:8080 when the
// dev server runs inside Docker).
const apiTarget = process.env.VITE_API_TARGET ?? 'http://localhost:8080';

export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  test: {
    // Logic tests run in the node environment; components are rendered to
    // static markup with react-dom/server, so no DOM is instantiated.
    environment: 'node',
    include: ['src/**/*.test.{ts,tsx}'],
  },
  server: {
    host: true,
    // Lets a browser container reach the dev server as host.docker.internal.
    allowedHosts: ['host.docker.internal'],
    proxy: {
      '/api': {
        target: apiTarget,
        changeOrigin: true,
      },
    },
  },
});
