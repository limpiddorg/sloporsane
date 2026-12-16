import { readFileSync, statSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join, resolve } from 'node:path';

const [input, output] = process.argv.slice(2);
if (!input || !output || process.argv.length !== 4) {
  console.error('Usage: node integrations/web/frontend/render-review.mjs review.json review.html');
  process.exit(2);
}

try {
  const dependencies = resolve(process.env.SOS_BUILD_DIR || join(import.meta.dirname, '../../../build-ai'), 'web-frontend/node_modules');
  const require = createRequire(join(dependencies, '../package.json'));
  const { outputFiles } = await require('esbuild').build({ entryPoints: [join(import.meta.dirname, 'src/lib/review-document.ts')],
    bundle: true, write: false, platform: 'node', format: 'esm', nodePaths: [dependencies] });
  const { MAX_REVIEW_BYTES, renderReviewDocument } = await import(`data:text/javascript;base64,${Buffer.from(outputFiles[0].contents).toString('base64')}`);
  if (statSync(input).size > MAX_REVIEW_BYTES) throw new Error('Review JSON exceeds the 16 MiB limit.');
  const review = JSON.parse(readFileSync(input, 'utf8'));
  if (!Number.isSafeInteger(review?.revision) || review.revision < 0 || !Array.isArray(review.steps) ||
      !Array.isArray(review.corrections) || !Array.isArray(review.removedSteps) || typeof review.conclusion !== 'string')
    throw new Error('Expected a ReviewDocument JSON object.');

  const styles = ['tokens.css', 'typography.css', 'components.css', 'review.css']
    .map(name => readFileSync(join(import.meta.dirname, 'src', name), 'utf8'));
  styles[1] = styles[1].replace(/^@import '(@fontsource-variable\/dm-sans\/[^']+)';$/gm, (_, name) =>
    name.endsWith('-italic.css') ? '' : readFileSync(join(dependencies, name), 'utf8').replace(
      /url\((\.\/files\/[^)]+\.woff2)\)/g,
      (_, path) => `url(data:font/woff2;base64,${readFileSync(join(dependencies, dirname(name), path)).toString('base64')})`));
  styles.push(`/*\n${readFileSync(join(dependencies, '@fontsource-variable/dm-sans/LICENSE'), 'utf8')}\n*/`);
  writeFileSync(output, renderReviewDocument(review, styles.join('\n')), { flag: 'wx', mode: 0o600 });
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
