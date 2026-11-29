import { existsSync, readFileSync } from 'node:fs'
import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

// Includes the subtitle worker, which Vite builds separately from the main chunks.
const browserPackages = [
  '@vue/reactivity',
  '@vue/runtime-core',
  '@vue/runtime-dom',
  '@vue/shared',
  'abslink',
  'hls.js',
  'jassub',
  'lfa-ponyfill',
  'libpgs',
  'rvfc-polyfill',
  'throughput',
  'vue-router',
]
const metadataOnly = new Set(['abslink', 'lfa-ponyfill', 'throughput'])

function thirdPartyNotices() {
  return {
    name: 'jzmedia-third-party-notices',
    apply: 'build',
    generateBundle() {
      const notices = browserPackages.map(name => {
        const directory = new URL(`./node_modules/${name}/`, import.meta.url)
        const pkg = JSON.parse(readFileSync(new URL('package.json', directory), 'utf8'))
        const licenseFile = new URL('LICENSE', directory)
        if (metadataOnly.has(name) && !existsSync(licenseFile)) {
          return `${name} ${pkg.version}\nLicense declared in package.json: ${pkg.license}\nSource: ${pkg.repository.url}`
        }
        return `${name} ${pkg.version}\n${readFileSync(licenseFile, 'utf8').trimEnd()}`
      })
      this.emitFile({
        type: 'asset',
        fileName: 'THIRD-PARTY-NOTICES.txt',
        source: [
          'jzmedia web: licenses and package declarations for bundled JavaScript',
          'The license for the bundled Liberation Sans font is in licenses/liberation-sans.txt.',
          ...notices,
        ].join('\n\n') + '\n',
      })
    },
  }
}

export default defineConfig(({ mode }) => {
  // VITE_API_TARGET：dev 代理的后端地址，默认 8080；本机可在 .env.local 覆盖。
  const target = loadEnv(mode, process.cwd(), '').VITE_API_TARGET || 'http://127.0.0.1:8080'
  return {
    plugins: [vue(), thirdPartyNotices()],
    // jassub 依赖内含 new Worker(new URL(...)) 模式，iife 格式无法代码分割（构建报错）；
    // 实际运行时我们显式传 workerUrl（见 src/jassubLoader.js），这里只为构建通过
    worker: { format: 'es' },
    server: {
      port: 5173,
      proxy: {
        '/api': target,
        '/help': target,
        '/posters': target
      }
    }
  }
})
