/**
 * Asks the OSV database (https://osv.dev) whether any dependency, Java or npm, direct or transitive, has a known
 * vulnerability, and fails if one does. Runs in the CI on every change and once a week, because a dependency that
 * was clean when it was added can be found vulnerable later.
 *
 *   node scripts/osv-check.mjs
 *
 * What is sent: names and versions of public packages, which this public repository lists anyway. Nothing else.
 */
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { annotate, annotateCrashes, annotateMavenErrors } from './annotate.mjs';

annotateCrashes('Dependency check');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const API = 'https://api.osv.dev/v1';

/**
 * Findings examined and accepted, by OSV id, each with the reason. An entry is a decision, not a silencer: it is
 * reviewed whenever the package changes, and removed once the package no longer needs it.
 */
const ACCEPTED = {};

// Positive control: an empty answer must mean "nothing known", not "the service or its format changed".
// lodash 4.17.15 has had published advisories since 2020 (prototype pollution, CVE-2020-8203).
const known = { ecosystem: 'npm', name: 'lodash', version: '4.17.15', scope: 'control' };
const control = await vulnerabilities([known], false);
if (control.length === 0) throw new Error('OSV did not report a known vulnerability, so its silence proves nothing');

const packages = [...mavenPackages(), ...npmPackages()];
const found = await vulnerabilities(packages);
const open = found.filter((f) => !ACCEPTED[f.id]);
for (const f of found) {
  const status = ACCEPTED[f.id] ? `accepted: ${ACCEPTED[f.id]}` : 'OPEN';
  console.log(`${f.id} ${f.package} ${f.version} (${f.scope}) [${status}]\n    ${f.summary}`);
}
const counts = `${packages.filter((p) => p.ecosystem === 'Maven').length} Java and `
  + `${packages.filter((p) => p.ecosystem === 'npm').length} npm packages`;
if (open.length) {
  for (const f of open) annotate('error', `Vulnerable dependency: ${f.package} ${f.version}`, `${f.id}: ${f.summary}`);
  console.log(`\n${open.length} known vulnerabilities in ${counts}.`);
  process.exit(1);
}
const summary = `No known vulnerability in ${counts}`
  + (found.length ? ` (${found.length} accepted; see scripts/osv-check.mjs)` : '');
console.log(`\n${summary}.`);
annotate('notice', 'Dependency check', summary);

/** Every resolved Java dependency of every module, test ones included. */
function mavenPackages() {
  const scratch = mkdtempSync(path.join(tmpdir(), 'morph-osv-'));
  const list = path.join(scratch, 'dependencies.txt');
  try {
    // compile: modules depend on each other, and Maven resolves them from this build only after compiling them.
    const args = ['-B', '-q', 'compile', 'dependency:list', `-DoutputFile=${list}`, '-DappendOutput=true'];
    const windows = process.platform === 'win32';
    // On Windows mvnw is a .cmd that needs a shell; the arguments are constants and a path without spaces.
    const options = { cwd: root, encoding: 'utf8', maxBuffer: 64 << 20 };
    const maven = windows
      ? spawnSync([String.raw`.\mvnw.cmd`, ...args].join(' '), { ...options, shell: true })
      : spawnSync('./mvnw', args, options);
    if (maven.status !== 0) {
      const output = `${maven.stdout ?? ''}${maven.stderr ?? ''}${maven.error ?? ''}`;
      console.log(output);
      annotateMavenErrors('Dependency check: Maven', output);
      throw new Error('Maven could not list the dependencies');
    }
    const unique = new Map();
    for (const line of readFileSync(list, 'utf8').split('\n')) {
      const parts = line.trim().split(' ')[0].split(':');
      if (parts.length < 5 || parts[0] === 'io.github.henryklayvin.morph') continue;
      const [group, artifact] = parts;
      const version = parts.at(-2);
      const scope = parts.at(-1);
      const name = `${group}:${artifact}`;
      unique.set(`${name}:${version}`, { ecosystem: 'Maven', name, version, scope });
    }
    if (unique.size === 0) throw new Error('No Java dependency was listed');
    return [...unique.values()];
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
}

/** Every package in the lock file of the interface; only some of them reach the browser. */
function npmPackages() {
  const lock = JSON.parse(readFileSync(path.join(root, 'web', 'package-lock.json'), 'utf8'));
  return Object.entries(lock.packages)
    .filter(([key, entry]) => key !== '' && entry.version && !entry.link)
    .map(([key, entry]) => ({
      ecosystem: 'npm',
      name: entry.name ?? key.slice(key.lastIndexOf('node_modules/') + 'node_modules/'.length),
      version: entry.version,
      scope: entry.dev ? 'build' : 'browser',
    }));
}

async function vulnerabilities(list, describe = true) {
  const findings = [];
  for (let start = 0; start < list.length; start += 500) {
    const batch = list.slice(start, start + 500);
    const { results } = await post('/querybatch', {
      queries: batch.map((p) => ({ package: { ecosystem: p.ecosystem, name: p.name }, version: p.version })),
    });
    for (let i = 0; i < batch.length; i++) {
      for (const { id } of results[i]?.vulns ?? []) {
        const details = describe ? await get(`/vulns/${encodeURIComponent(id)}`) : {};
        const p = batch[i];
        findings.push({ id, package: p.name, version: p.version, scope: p.scope,
          summary: details.summary ?? details.details?.split('\n')[0] ?? '' });
      }
    }
  }
  return findings;
}

async function post(route, body) {
  const response = await fetch(API + route, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    signal: AbortSignal.timeout(60_000),
  });
  if (!response.ok) throw new Error(`OSV answered ${response.status} to ${route}`);
  return response.json();
}

async function get(route) {
  const response = await fetch(API + route, { signal: AbortSignal.timeout(60_000) });
  if (!response.ok) throw new Error(`OSV answered ${response.status} to ${route}`);
  return response.json();
}
