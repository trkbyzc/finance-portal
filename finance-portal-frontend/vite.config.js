import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  // Geliştirme sunucusu, canlıdaki nginx ile AYNI yol dağıtımını yapar:
  // haber uçları ayrı servise (8082), geri kalan tüm API çağrıları backend'e (8081).
  // Haberler backend'den çıkıp kendi servisine taşındığında yerel ortam bu
  // dağıtım olmadan /api/v1/news için 404 alıyordu.
  // Sıra önemli: Vite anahtarları yazıldığı sırayla dener, ilk eşleşen kazanır.
  server: {
    proxy: {
      '/api/v1/news': { target: 'http://localhost:8082' },
      '/api': { target: 'http://localhost:8081' },
    },
  },
  test: {
    globals: true,
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.js'],
    css: false,
    coverage: {
      provider: 'v8',
      reporter: ['text', 'html', 'lcov'],
      include: ['src/**/*.{js,jsx}'],
      exclude: [
        'src/main.jsx',
        'src/**/index.js',
        'src/test/**',
        '**/*.test.{js,jsx}',
        // 3rd-party'i wrap eden i18n + assets coverage'a değer eklemez
        'src/i18n/**',
        'src/assets/**',
      ],
    },
  },
})
