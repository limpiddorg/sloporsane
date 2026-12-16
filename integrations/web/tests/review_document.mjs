import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { test } from 'node:test';

const root = resolve(import.meta.dirname, '../../..');
const cli = join(root, 'integrations/web/frontend/render-review.mjs');
const temporary = resolve(process.env.SOS_BUILD_DIR || join(root, 'build-ai'));

function files(t) {
  mkdirSync(temporary, { recursive: true });
  const dir = mkdtempSync(join(temporary, 'review-converter-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return [join(dir, 'review.json'), join(dir, 'review.html')];
}

const convert = (input, output) => spawnSync(process.execPath, [cli, input, output], { cwd: root, encoding: 'utf8' });

test('prepared ReviewDocument becomes standalone HTML with citations and offline prose', t => {
  const [input, output] = files(t);
  const patch = 'diff --git a/src/main.mjs b/src/main.mjs\n@@ -1 +1 @@\n-export const count = 1;\n+export const count = 2;\n';
  const base = '1'.repeat(40), head = '2'.repeat(40);
  const document = {
    title: 'Update the count', objective: 'Increase the count.', revision: 1, conclusion: 'Recorded result.', corrections: [], removedSteps: [],
    git: { base, head, mergeBase: base, patch,
      files: [{ path: 'src/main.mjs', previousPath: '', type: 'modified', added: 1, removed: 1, provenance: 'attributed', steps: [0] }] },
    steps: [{ identity: 'set-count', title: 'Set the count', objective: 'Set the count to two.',
      explanation: 'A **fixed count**. [Reference](https://example.test/) <script>unsafe</script>',
      versions: [], plannedChecks: [], technicalCompletion: true, authorValidation: true,
      validationScope: { generation: 1, boundary: 1, authorValidated: true }, commands: [], commandsOmitted: false,
      substeps: [{ title: 'Set the count', intention: '', changes: '', explanation: 'Use two.', unnecessary: false,
        files: [{ path: 'src/main.mjs', evidence: { patch, explanations: [] } }] }] }],
    analysis: { status: 'ready', brief: { delivered: [{ text: 'Sets the count to two.', path: 'src/main.mjs', side: 'new', line: 1 }] } },
    results: [{ kind: 'terminal', name: 'After', command: 'node src/main.mjs', output: '<result>', exitCode: 0, commit: head }],
  };
  writeFileSync(input, JSON.stringify(document));
  const result = convert(input, output);
  assert.equal(result.status, 0, result.stderr);
  const html = readFileSync(output, 'utf8');
  assert.match(html, /What shipped[\s\S]*href="#delivered-file-1-R1">src\/main\.mjs:1/);
  assert.match(html, /View identical final diff/);
  assert.match(html, /<strong>fixed count<\/strong>/);
  assert.match(html, /<span class="offline-link">Reference<\/span>/);
  assert.match(html, /\$ node src\/main\.mjs\n&lt;result&gt;/);
  assert.match(html, /data:font\/woff2;base64,/);
  assert.doesNotMatch(html, /<script\b|(?:href|src)="https?:/);
});

test('the CLI rejects a different input format and never replaces an existing report', t => {
  const [input, output] = files(t);
  writeFileSync(input, JSON.stringify({ manifest: {}, sha256: 'not a review document' }));
  const invalid = convert(input, output);
  assert.notEqual(invalid.status, 0);
  assert.match(invalid.stderr, /Expected a ReviewDocument JSON object/);
  writeFileSync(input, JSON.stringify({ revision: 1, conclusion: '', steps: [], corrections: [], removedSteps: [] }));
  writeFileSync(output, 'existing report');
  const existing = convert(input, output);
  assert.notEqual(existing.status, 0);
  assert.equal(readFileSync(output, 'utf8'), 'existing report');
});
