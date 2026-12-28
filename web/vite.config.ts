import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { VitePWA } from 'vite-plugin-pwa'

const nodeProcess = (
  globalThis as {
    process?: {
      cwd?: () => string
      env?: Record<string, string | undefined>
    }
  }
).process

// Minimal structural typing avoids requiring @types/node in web/package.json.
type ProxyResEventEmitter = {
  on?: (
    event: 'proxyRes',
    listener: (
      proxyRes: { headers: Record<string, string | string[] | undefined> },
      req: { url?: string },
    ) => void,
  ) => void
}

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, nodeProcess?.cwd?.() ?? '.', '')
  const apiProxyTarget =
    nodeProcess?.env?.VITE_API_PROXY_TARGET?.trim() ||
    env.VITE_API_PROXY_TARGET?.trim() ||
    'http://127.0.0.1:8080'

  return {
    plugins: [
      vue({
        template: {
          compilerOptions: {
            // Allow <foliate-view> custom element from foliate-js
            isCustomElement: (tag) => tag === 'foliate-view',
          },
        },
      }),
      VitePWA({
        registerType: 'autoUpdate',
        // Keep SW disabled in dev so HMR updates are never shadowed by a stale Service Worker.
        devOptions: {
          enabled: false,
        },
        includeAssets: ['icon.svg', 'icon-192.png', 'icon-512.png'],
        manifest: {
          name: 'online-reader',
          short_name: 'Reader',
          description: 'Self-hosted multi-user book-source & local TXT/EPUB web reader',
          lang: 'zh-CN',
          theme_color: '#0f172a',
          background_color: '#0f172a',
          display: 'standalone',
          orientation: 'any',
          start_url: '/',
          scope: '/',
          icons: [
            {
              src: '/icon.svg',
              sizes: 'any',
              type: 'image/svg+xml',
              purpose: 'any',
            },
            {
              src: '/icon-192.png',
              sizes: '192x192',
              type: 'image/png',
              purpose: 'any maskable',
            },
            {
              src: '/icon-512.png',
              sizes: '512x512',
              type: 'image/png',
              purpose: 'any maskable',
            },
          ],
        },
        workbox: {
          globPatterns: ['**/*.{js,css,html,ico,png,svg,woff2}'],
          globIgnores: ['**/fonts/lxgw-*'],
          navigateFallback: '/index.html',
          navigateFallbackDenylist: [/^\/api\//],
          runtimeCaching: [
            {
              urlPattern: ({ url }) => url.pathname.startsWith('/api/'),
              handler: 'NetworkOnly',
            },
            {
              urlPattern: /\/fonts\/.*\.(?:woff2|ttf|otf)$/i,
              handler: 'CacheFirst',
              options: {
                cacheName: 'reader-fonts',
                expiration: {
                  maxEntries: 4,
                  maxAgeSeconds: 365 * 24 * 60 * 60,
                },
                cacheableResponse: {
                  statuses: [0, 200],
                },
              },
            },
          ],
        },
      }),
    ],
    server: {
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      proxy: {
        '/api': {
          target: apiProxyTarget,
          changeOrigin: false,
          timeout: 0,
          proxyTimeout: 0,
          configure: (proxy) => {
            ;(proxy as ProxyResEventEmitter).on?.('proxyRes', (proxyRes, req) => {
              const contentType = String(proxyRes.headers['content-type'] ?? '')
              if (
                contentType.includes('text/event-stream') ||
                (req.url ?? '').startsWith('/api/search/stream')
              ) {
                proxyRes.headers['cache-control'] = 'no-cache'
                proxyRes.headers['x-accel-buffering'] = 'no'
              }
            })
          },
        },
      },
    },
  }
})
