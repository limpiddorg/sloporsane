import { execFileSync } from 'node:child_process';
import { createRequire } from 'node:module';
import { dirname, join, resolve, delimiter } from 'node:path';
import { fileURLToPath } from 'node:url';

const frontend = dirname(fileURLToPath(import.meta.url));
const root = resolve(frontend, '../../..');
const dependencies = join(root, 'build-ai/web-frontend/node_modules');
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
const fixtureId = '\0virtual:sos-gallery';

export default {
  root: frontend,
  base: './',
  publicDir: false,
  cacheDir: join(root, 'build-ai/web-frontend/vite-cache'),
  resolve: { alias: svelteAliases },
  plugins: [
    {
      name: 'sos-gallery-fixtures',
      resolveId(id) { if (id === 'virtual:sos-gallery') return fixtureId; },
      load(id) {
        if (id !== fixtureId) return;
        for (const file of ['fixtures.py', 'controller.py', 'content.py', 'gallery_data.py', 'implementation_content.py', 'syntax.py']) {
          this.addWatchFile(join(root, 'integrations/web/src/sos_web', file));
        }
        const data = execFileSync(process.env.SOS_WEB_PYTHON || join(root, 'build-ai/web-venv/bin/python'), ['-m', 'sos_web.gallery_data'], {
          encoding: 'utf8', env: { ...process.env, PYTHONDONTWRITEBYTECODE: '1',
            PYTHONPATH: [join(root, 'integrations/tui/src'), join(root, 'integrations/web/src')].join(delimiter) },
        });
        return `const fixtures = ${data}; export default fixtures.discussion; export const implementations = fixtures.implementation;`;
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
  build: { outDir: join(root, 'build-ai/web-dist'), emptyOutDir: true,
    rollupOptions: { input: { gallery: join(frontend, 'index.html'), native: join(frontend, 'native.html') } } },
};
