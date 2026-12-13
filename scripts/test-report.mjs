/**
 * Sums up the Surefire reports and fails when a test was skipped that has no business being skipped here. A skipped
 * test looks exactly like a passing one in a green build, so the expected ones are listed by name.
 *
 *   node scripts/test-report.mjs [label]
 *
 * On GitHub Actions the result is also published as an annotation, which is readable without downloading logs.
 */
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { annotate } from './annotate.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

/** Tests that may be skipped, per platform. Anything else skipped is a failure. */
const MAY_SKIP = {
  win32: [
    'WorkspacesTest.directoriesArePrivateOnPosix', // there are no POSIX permissions on NTFS
    'WorkspacesTest.deletionDoesNotFollowSymbolicLinks', // creating links needs a privilege most accounts lack
    // Windows offers no network sandbox without administrator rights (docs/adr/0016).
    'NetworkSandboxTest.inTheSandboxNothingGetsOut',
    'NetworkSandboxTest.aSandboxedConverterIsStillKilledAtTheTimeout',
  ],
};

export function collect() {
  const totals = { tests: 0, skipped: [], failed: [] };
  const modules = [root, path.join(root, 'providers')].flatMap((d) => readdirSync(d).map((n) => path.join(d, n)));
  for (const module of modules) {
    const reports = path.join(module, 'target', 'surefire-reports');
    if (!existsSync(reports)) continue;
    for (const file of readdirSync(reports).filter((n) => n.startsWith('TEST-') && n.endsWith('.xml'))) {
      const xml = readFileSync(path.join(reports, file), 'utf8');
      for (const [, attributes, body = ''] of xml.matchAll(/<testcase\b([^>]*?)(?:\/>|>([\s\S]*?)<\/testcase>)/g)) {
        const attribute = (key) => new RegExp(`\\b${key}="([^"]*)"`).exec(attributes)?.[1] ?? '';
        const name = `${attribute('classname').split('.').at(-1)}.${attribute('name').replace(/\(.*$/, '')}`;
        totals.tests++;
        if (/<skipped\b/.test(body)) totals.skipped.push(name);
        if (/<(failure|error)\b/.test(body)) {
          const message = /<(?:failure|error)\b[^>]*?\bmessage="([^"]*)"/.exec(body)?.[1] ?? '';
          const trace = /<!\[CDATA\[([\s\S]*?)\]\]>/.exec(body)?.[1] ?? '';
          const detail = `${unescapeXml(message)}\n${trace.split('\n').slice(0, 8).join('\n')}`.trim();
          totals.failed.push({ name, detail });
        }
      }
    }
  }
  return totals;
}

function unescapeXml(text) {
  const entities = { lt: '<', gt: '>', quot: '"', apos: "'", amp: '&', '#10': '\n', '#13': '\r', '#9': '\t' };
  return text.replace(/&(lt|gt|quot|apos|amp|#10|#13|#9);/g, (_, entity) => entities[entity]);
}

export function summarize({ tests, skipped, failed }) {
  const names = skipped.length ? `: ${skipped.join(', ')}` : '';
  return `${tests} tests, ${failed.length} failed, ${skipped.length} skipped${names}`;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const label = process.argv[2] ?? `${process.platform}`;
  const totals = collect();
  const unexpected = totals.skipped.filter((name) => !(MAY_SKIP[process.platform] ?? []).includes(name));
  report('notice', `Tests ${label}`, summarize(totals));
  for (const { name, detail } of totals.failed.slice(0, 8)) report('error', `${name} (${label})`, detail);
  if (unexpected.length) report('error', `Unexpected skip (${label})`, unexpected.join(', '));
  if (totals.tests === 0) report('error', `No reports (${label})`, 'No Surefire report was found.');
  process.exit(totals.tests === 0 || totals.failed.length || unexpected.length ? 1 : 0);
}

function report(level, title, message) {
  console.log(`${title}: ${message}`);
  annotate(level, title, message);
}
