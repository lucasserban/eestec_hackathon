import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

// In development, proxy the API to a locally running filegrid-api (or the gateway).
export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    port: 5173,
    proxy: {
      // secure:false: the local gateway (FILEGRID_API=https://127.0.0.1) uses a self-signed certificate.
      '/api': { target: process.env.FILEGRID_API ?? 'http://localhost:8080', changeOrigin: true, secure: false },
    },
  },
  build: { chunkSizeWarningLimit: 900 },
})
