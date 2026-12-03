import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import tailwindcss from '@tailwindcss/vite'

export default defineConfig({
  plugins: [vue(), tailwindcss()],
  // Relative asset URLs: the service puts a <base href> in index.html, so the same build works at the
  // domain's root and under a path (BASE_URL=myapp serves it at /myapp/).
  base: './',
  build: {
    // On the service's classpath as /static (see backend/build.gradle)
    outDir: '../backend/build/frontend/static',
    emptyOutDir: true
  },
  server: {
    // Several instances (dev, stg) can each have a UI: API_TARGET=http://localhost:7071 UI_PORT=5174 npx vite
    port: Number(process.env.UI_PORT || 5173),
    proxy: {
      '/api': {
        target: process.env.API_TARGET || 'http://localhost:7070',
        changeOrigin: true
      }
    }
  }
})
