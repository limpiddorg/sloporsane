import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join, resolve, delimiter } from 'node:path';
import { fileURLToPath } from 'node:url';

const frontend = dirname(fileURLToPath(import.meta.url));
const root = resolve(frontend, '../../..');
const build = resolve(process.env.SOS_BUILD_DIR || join(root, 'build-ai'));
const dependencies = join(build, 'web-frontend/node_modules');
const require = createRequire(join(dependencies, '../package.json'));
const { svelte } = await import(/* @vite-ignore */ require.resolve('@sveltejs/vite-plugin-svelte'));
// Respect Svelte's browser exports even though its installation is outside the source tree.
const svelteAliases = Object.entries(require('svelte/package.json').exports).flatMap(([key, entry]) => {
  const target = typeof entry === 'string' ? entry : entry.browser ?? entry.default;
  return target ? [{ find: new RegExp(`^svelte${key.slice(1).replaceAll('.', '\\.')}$`),
    replacement: join(dependencies, 'svelte', target) }] : [];
});
const tokenSource = join(root, 'integrations/tui/src/sos_tui/visual_tokens.py');
const tokenAdapter = join(root, 'integrations/web/src/sos_web/design_tokens.py');
const tokenId = '\0virtual:sos-tokens.css';
const version = process.env.SOS_VERSION || 'dev';

export default {
  root: frontend,
  define: { __SOS_VERSION__: JSON.stringify(/^v?\d+\.\d+\.\d+$/.test(version) ? `v${version.replace(/^v/, '')}` : 'dev') },
  base: '/',
  publicDir: false,
  cacheDir: join(build, 'web-frontend/vite-cache'),
  optimizeDeps: {
    // The syntax worker loads later; discovering its dependency then reloads the UI.
    include: ['highlight.js/lib/common'],
    // The PDF worker is a URL asset, not a module to pre-bundle.
    exclude: ['pdfjs-dist/build/pdf.worker.min.mjs?url'],
  },
  resolve: { alias: [...svelteAliases,
    { find: 'highlight.js', replacement: join(dependencies, 'highlight.js') },
    { find: 'pdfjs-dist', replacement: join(dependencies, 'pdfjs-dist') },
    { find: 'katex', replacement: join(dependencies, 'katex') },
    { find: '@lucide/svelte', replacement: join(dependencies, '@lucide/svelte/dist/lucide-svelte.js') },
    { find: '@fontsource-variable/dm-sans', replacement: join(dependencies, '@fontsource-variable/dm-sans') },
    { find: 'markdown-it', replacement: join(dependencies, 'markdown-it/dist/markdown-it.js') }] },
  plugins: [
    {
      name: 'sos-development-screens',
      apply: 'serve',
      resolveId(id) { if (id === 'virtual:sos-screens') return '\0virtual:sos-screens'; },
      load(id) {
        if (id !== '\0virtual:sos-screens') return;
        for (const name of ['fixtures.py', 'gallery.py']) this.addWatchFile(join(root, 'integrations/web/tests/preview', name));
        const data = execFileSync(process.env.SOS_WEB_PYTHON || 'python3', ['-B', '-m', 'preview.gallery'], {
          encoding: 'utf8', env: { ...process.env, PYTHONPATH: join(root, 'integrations/web/tests') },
        });
        return `export default ${data};`;
      },
    },
    {
      name: 'sos-design-licenses',
      generateBundle() {
        const packages = ['@fontsource-variable/dm-sans', '@lucide/svelte', 'highlight.js', 'katex', 'pdfjs-dist'];
        this.emitFile({ type: 'asset', fileName: 'assets/preview.html', source: readFileSync(join(frontend, 'assets/preview.html')) });
        this.emitFile({ type: 'asset', fileName: 'sos-video.js', source: readFileSync(join(frontend, 'sos-video.js')) });
        this.emitFile({ type: 'asset', fileName: 'assets/design-system-licenses.txt',
          source: packages.map(name => `${name}\n\n${readFileSync(join(dependencies, name, 'LICENSE'), 'utf8')}`).join('\n\n') });
      },
    },
    {
      name: 'sos-visual-tokens',
      resolveId(id) { if (id === 'virtual:sos-tokens.css') return tokenId; },
      load(id) {
        if (id !== tokenId) return;
        this.addWatchFile(tokenSource);
        this.addWatchFile(tokenAdapter);
        return execFileSync(process.env.SOS_WEB_PYTHON || 'python3', ['-m', 'sos_web.design_tokens'], {
          encoding: 'utf8',
          env: { ...process.env, PYTHONDONTWRITEBYTECODE: '1',
            PYTHONPATH: [join(root, 'integrations/tui/src'), join(root, 'integrations/web/src')].join(delimiter) },
        });
      },
      handleHotUpdate({ file, server }) {
        if (file === tokenSource || file === tokenAdapter) {
          const module = server.moduleGraph.getModuleById(tokenId);
          if (module) server.moduleGraph.invalidateModule(module);
          server.ws.send({ type: 'full-reload' });
          return [];
        }
      },
    },
    svelte({ configFile: false }),
  ],
  server: { host: '127.0.0.1', port: 5173, strictPort: true,
    fs: { allow: [frontend, dependencies] } },
  preview: { host: '127.0.0.1', port: 5173, strictPort: true },
  // The host's font-src policy only allows same-origin URLs, not data URIs.
  build: { outDir: join(build, 'web-dist'), emptyOutDir: true, assetsInlineLimit: file => file.endsWith('.woff2') ? false : undefined },
};
