// Keep installed packages, caches and generated files out of the source tree.
import { copyFileSync, mkdirSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';

const frontend = dirname(fileURLToPath(import.meta.url));
const root = resolve(frontend, '../../..');
const build = resolve(process.env.SOS_BUILD_DIR || join(root, 'build-ai'));
const work = join(build, 'web-frontend');
const command = process.argv[2];
const commands = ['install', 'check', 'build', 'dev', 'preview'];
if (!commands.includes(command)) {
  console.error(`Usage: node integrations/web/frontend/tasks.mjs ${commands.join('|')}`);
  process.exit(2);
}
mkdirSync(work, { recursive: true });
const env = { ...process.env, npm_config_cache: join(build, 'npm-cache') };
let executable = process.execPath;
let args;
if (command === 'install') {
  for (const name of ['package.json', 'package-lock.json']) {
    copyFileSync(join(frontend, name), join(work, name));
  }
  executable = 'npm';
  args = ['ci', '--prefix', work, '--ignore-scripts', '--no-audit', '--no-fund'];
} else if (command === 'check') {
  args = [join(work, 'node_modules/svelte-check/bin/svelte-check'), '--workspace', frontend,
    '--tsconfig', './tsconfig.json', '--fail-on-warnings'];
} else {
  args = [join(work, 'node_modules/vite/bin/vite.js'), ...(command === 'dev' ? [] : [command]),
    '--config', join(frontend, 'vite.config.mjs'), '--configLoader', 'runner', ...process.argv.slice(3)];
}
const result = spawnSync(executable, args, { cwd: root, env, stdio: 'inherit' });
if (result.error) console.error(result.error.message);
process.exit(result.status ?? 1);
