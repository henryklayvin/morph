/**
 * Privacy proven by the kernel: with no network interface but loopback, every operation must work through the CLI and
 * through Morph Local, and the kernel must count no attempt to reach anywhere else. Linux only; uses the packaged
 * application.
 *
 *   ./mvnw package -Prequire-web
 *   unshare -rn sh -c 'ip link set lo up && node scripts/offline-check.mjs'
 *
 * Where unprivileged user namespaces are restricted (Ubuntu 24.04), create the namespace with sudo; see the CI.
 * JAVA_HOME selects the runtime.
 */
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs';
import { connect } from 'node:net';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { annotate, annotateCrashes } from './annotate.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const fixture = (name) => path.join(root, 'test-fixtures', name);
const SAMPLES = { png: 'screenshot.png', jpeg: 'quadrants.jpg', pdf: 'document-3-pages.pdf' };
annotateCrashes('Offline check');

// Without this, a machine that is simply online would "pass": nothing here may claim to be offline without being so.
const interfaces = readFileSync('/proc/net/dev', 'utf8').trim().split('\n').slice(2).map((l) => l.split(':')[0].trim());
assert.deepEqual(interfaces, ['lo'], 'Run inside a network namespace that has only the loopback interface');

/** Packets the kernel could not send because there is no route: every attempt to leave this computer. */
function attemptsToLeave() {
  const [names, values] = readFileSync('/proc/net/snmp', 'utf8').split('\n').filter((l) => l.startsWith('Ip:'))
    .map((l) => l.split(/\s+/));
  const ipv4 = Number(values[names.indexOf('OutNoRoutes')]);
  const ipv6 = existsSync('/proc/net/snmp6')
    ? Number(/^Ip6OutNoRoutes\s+(\d+)/m.exec(readFileSync('/proc/net/snmp6', 'utf8'))?.[1] ?? 0)
    : 0;
  assert.ok(Number.isInteger(ipv4) && Number.isInteger(ipv6), 'cannot read the kernel counters');
  return ipv4 + ipv6;
}

const target = path.join(root, 'morph-cli', 'target');
const distribution = readdirSync(target).find((n) => existsSync(path.join(target, n, 'morph', 'lib')));
assert.ok(distribution, 'Run ./mvnw package -Prequire-web first');
const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
const scratch = mkdtempSync(path.join(tmpdir(), 'morph-offline-'));
const morphArgs = (...args) => [
  '--enable-native-access=ALL-UNNAMED', `-Djava.io.tmpdir=${scratch}`,
  '-cp', path.join(target, distribution, 'morph', 'lib', '*'), 'io.github.henryklayvin.morph.cli.Main', ...args,
];
const morph = (...args) => execFileSync(java, morphArgs(...args), { encoding: 'utf8' });

const before = attemptsToLeave();
const { operations } = JSON.parse(morph('formats', '--json'));
assert.ok(operations.length > 0, 'no operation announced');

for (const { id, source, target: format } of operations) {
  const out = mkdtempSync(path.join(scratch, 'cli-'));
  const { results } = JSON.parse(morph('convert', fixture(SAMPLES[source]), '--to', format, '--dir', out, '--json'));
  assert.ok(results[0].ok && results[0].outputs.length > 0, id);
  console.log(`ok    CLI          ${id}`);
}
await throughMorphLocal(operations);

assert.equal(attemptsToLeave() - before, 0, 'something tried to reach another computer');
console.log('ok    the kernel counted no attempt to leave this computer');

// Positive control: the same counter must notice a deliberate attempt (192.0.2.1 is reserved for documentation).
const code = await new Promise((resolve) => {
  const socket = connect({ host: '192.0.2.1', port: 9 });
  socket.on('error', (e) => resolve(e.code));
  socket.on('connect', () => resolve('connected'));
});
assert.equal(code, 'ENETUNREACH');
assert.ok(attemptsToLeave() > before, 'the counter does not work, so the zero above proves nothing');
console.log('ok    a deliberate attempt was counted');

rmSync(scratch, { recursive: true, force: true });
const summary = `${operations.length} operations through the CLI and through Morph Local, with loopback only`;
console.log(`\n${summary}`);
annotate('notice', 'Offline check', `${summary}; zero attempts to leave`);
process.exit(0); // the timeout of the last race would otherwise keep the process around

async function throughMorphLocal(operations) {
  const child = spawn(java, morphArgs('web', '--no-browser'), { stdio: ['ignore', 'pipe', 'inherit'] });
  const exited = new Promise((resolve) => child.on('exit', resolve));
  let output = '';
  child.stdout.setEncoding('utf8').on('data', (chunk) => (output += chunk));
  try {
    let link;
    for (let i = 0; i < 400 && !link; i++) {
      link = /(http:\/\/127\.0\.0\.1:\d+)\/#code=(\S+)/.exec(output);
      if (!link) await sleep(50);
    }
    assert.ok(link, `morph web did not print a link: ${output}`);
    const [, origin, secret] = link;
    let token;
    const api = async (route, init = {}) => {
      const headers = { ...init.headers, ...(token && { Authorization: `Bearer ${token}` }) };
      const response = await fetch(`${origin}/api/v1${route}`, { ...init, headers });
      assert.ok(response.ok, `${route}: ${response.status} ${response.ok ? '' : await response.text()}`);
      return response;
    };
    const post = (route, body) =>
      api(route, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    token = (await (await post('/session', { code: secret })).json()).token;

    for (const { id, source, target: format } of operations) {
      const name = SAMPLES[source];
      const file = await (await api('/files', {
        method: 'POST',
        headers: { 'Content-Type': 'application/octet-stream', 'X-Morph-Filename': encodeURIComponent(name) },
        body: readFileSync(fixture(name)),
      })).json();
      let job = await (await post('/jobs', { inputs: [file.id], target: format, options: {} })).json();
      for (let i = 0; i < 1200 && ['QUEUED', 'RUNNING'].includes(job.state); i++) {
        await sleep(50);
        job = await (await api(`/jobs/${job.id}`)).json();
      }
      assert.equal(job.state, 'SUCCEEDED', `${id}: ${JSON.stringify(job)}`);
      const bytes = await (await api(`/jobs/${job.id}/outputs/0`)).arrayBuffer();
      assert.ok(bytes.byteLength > 0, id);
      console.log(`ok    Morph Local  ${id}`);
    }
    await api('/shutdown', { method: 'POST' });
    assert.equal(await Promise.race([exited, sleep(15_000, 'still running')]), 0);
  } finally {
    child.kill();
  }
}

function sleep(milliseconds, value) {
  return new Promise((resolve) => setTimeout(resolve, milliseconds, value));
}
