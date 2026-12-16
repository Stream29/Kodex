// Run as an unprivileged user. Only this process owns the temporary listener and backend.
import assert from 'node:assert/strict';
import { execFile, execFileSync, spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import { createRequire } from 'node:module';
import net from 'node:net';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { clients, endpoint, expectClosed, expectOpen } from './ingress-v11.mjs';

assert.notEqual(process.getuid(), 0);
const require = createRequire(import.meta.url);
const { WebSocket, WebSocketServer } = require('ws');
process.umask(0o077);
const dir = mkdtempSync('/tmp/kodex-ingress-');
const config = fileURLToPath(new URL('ingress-v11.conf', import.meta.url));
const driver = fileURLToPath(new URL('ingress-v11.mjs', import.meta.url));
const mark = randomBytes(16).toString('hex');
const env = { PATH: '/usr/bin:/bin:/usr/sbin', FREEZE_ID: randomBytes(16).toString('hex') };
const socketPath = `${dir}/backend.sock`;
let count = 0;
let held, proxy, pair, site, agent, rejected;
const backend = http.createServer((request, response) => {
  count++;
  if (request.url === '/stream') {
    held = response;
    response.writeHead(200, { 'Content-Type': 'text/event-stream' });
    response.write('data: active\n\n');
  } else if (request.url === '/healthz') {
    response.end('ok');
  } else {
    response.writeHead(404).end();
  }
});
const sockets = new WebSocketServer({ server: backend, path: '/agent/v1/connect' });
let upgrades = 0;
sockets.on('connection', peer => {
  upgrades++;
  peer.on('message', message => peer.send(`received:${message}`));
});

function connectAgent() {
  return new WebSocket(`wss://127.0.0.1:${site.port}/agent/v1/connect`, {
    ca: site.ca, servername: site.servername, handshakeTimeout: 5000,
  });
}

async function exchange(value) {
  const response = once(agent, 'message', { signal: AbortSignal.timeout(5000) });
  agent.send(value);
  const [message] = await response;
  assert.equal(message.toString(), `received:${value}`);
}

async function startBackend() {
  backend.listen(socketPath);
  await once(backend, 'listening');
}

async function stopBackend() {
  if (!backend.listening) return;
  const stopped = once(backend, 'close');
  backend.close();
  backend.closeAllConnections();
  await stopped;
}

async function startProxy() {
  const args = ['-f', config, '-d', dir];
  const options = { cwd: dir, env: { ...env, GATE: dir, PORT: String(site.port), MARK: mark } };
  execFileSync('/usr/sbin/httpd', [...args, '-t'], options);
  proxy = spawn('/usr/sbin/httpd', [...args, '-X'], { ...options, stdio: 'inherit' });
  for (let i = 0; i < 100 && proxy.exitCode === null; i++) {
    if (existsSync(`${dir}/httpd.pid`) && Number(readFileSync(`${dir}/httpd.pid`)) === proxy.pid) {
      try {
        const ready = await clients(site);
        ready.close();
        return;
      } catch { /* readiness only; no admission result is inferred */ }
    }
    await delay(50);
  }
  throw Error('isolated httpd did not become ready');
}

async function stopProxy() {
  if (!proxy || proxy.exitCode !== null || proxy.signalCode !== null) return;
  const stopped = once(proxy, 'exit');
  proxy.kill('SIGTERM');
  const limit = setTimeout(() => proxy.kill('SIGKILL'), 3000);
  try { await stopped; } finally { clearTimeout(limit); }
}

async function run(action, expectedFailure) {
  try {
    const { stdout } = await promisify(execFile)(process.execPath, [driver, action, dir], {
      cwd: dir, env, timeout: 15000,
    });
    process.stdout.write(stdout);
  } catch (error) {
    if (expectedFailure && error.code === 1 && !error.killed) {
      assert.match(error.stderr, expectedFailure);
      return;
    }
    throw error;
  }
  assert(!expectedFailure, `${action} unexpectedly succeeded`);
}

try {
  execFileSync('/opt/homebrew/opt/openssl@3/bin/openssl', [
    'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1',
    '-nodes', '-days', '1', '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost',
    '-addext', 'basicConstraints=critical,CA:FALSE',
    '-keyout', `${dir}/key.pem`, '-out', `${dir}/cert.pem`,
  ], { cwd: dir, env });
  const allocator = net.createServer();
  allocator.listen(0, '127.0.0.1');
  await once(allocator, 'listening');
  const { port } = allocator.address();
  await new Promise(done => allocator.close(done));
  writeFileSync(`${dir}/endpoint.json`, JSON.stringify({ port, mark }));
  site = endpoint(dir);
  await startBackend();
  await startProxy();
  pair = await clients(site);
  expectClosed(site, await pair.request('/healthz'));
  pair.close();
  // Bootstrap the isolated fixture only. Subsequent reopen must use the driver.
  writeFileSync(`${dir}/open`, '', { flag: 'wx' });
  pair = await clients(site);
  expectOpen(await pair.request('/healthz'));
  await run('verify_closed', /open marker present/);
  agent = connectAgent();
  await once(agent, 'open');
  await exchange('before');
  const stream = pair.h2.request({ ':path': '/stream' });
  stream.end();
  stream.setTimeout(15000, () => stream.destroy(Error('held stream timed out')));
  const [start] = await once(stream, 'data');
  assert.equal(start.toString(), 'data: active\n\n');
  const before = count;
  await run('close_ingress');
  assert.equal(count, before + 2, 'only the two pre-close probes may reach the backend');
  expectClosed(site, await pair.request('/healthz'));
  await run('verify_closed');
  rejected = connectAgent();
  const [, denial] = await once(rejected, 'unexpected-response', { signal: AbortSignal.timeout(6000) });
  expectClosed(site, [[denial.statusCode, denial.headers]]);
  for await (const _ of denial) { /* finish the rejected upgrade */ }
  assert(denial.complete);
  await exchange('completed');
  assert.equal(upgrades, 1);
  const closed = once(agent, 'close', { signal: AbortSignal.timeout(5000) });
  agent.close(1000);
  const [code] = await closed;
  assert.equal(code, 1000);
  console.log('admitted WSS channel completed; fresh upgrade refused by the gate');
  assert.equal(count, before + 2, 'a fenced request reached the backend');
  const drained = once(stream, 'end');
  let finish = '';
  stream.on('data', data => { finish += data; });
  held.end('data: complete\n\n');
  await drained;
  assert.equal(finish, 'data: complete\n\n');
  assert.equal(stream.rstCode, 0);
  console.log('same H2 session, same H1 socket, no new backend work, existing stream drained');
  pair.close();
  await stopBackend();
  await run('verify_closed');
  await run('reopen', /ENOENT.*backend\.sock/);
  await stopProxy();
  await run('verify_closed', /ECONNREFUSED/);
  await startProxy();
  await run('verify_closed');
  await startBackend();
  await run('verify_closed');
  await run('reopen');
  await run('verify_closed', /open marker present/);
  await stopBackend();
  // A missing upstream alone must not look like maintenance.
  pair = await clients(site);
  for (const [status, headers] of await pair.request('/healthz')) {
    assert(status >= 500);
    assert.equal(headers['x-kodex-maintenance'], undefined);
  }
  await run('close_ingress', /Expected values to be strictly equal/);
  assert(!existsSync(`${dir}/open`) && !existsSync(`${dir}/closed`));
  await run('verify_closed', /ENOENT.*closed/);
  console.log('backend absent, proxy restart, backend restart and explicit reopen verified');
} catch (error) {
  if (existsSync(`${dir}/httpd.log`)) console.error(readFileSync(`${dir}/httpd.log`, 'utf8').slice(-1200));
  throw error;
} finally {
  if (rejected?.readyState === WebSocket.CONNECTING) {
    rejected.on('error', () => {});
    rejected.terminate();
  }
  agent?.terminate();
  for (const peer of sockets.clients) peer.terminate();
  sockets.close();
  pair?.close();
  await stopProxy();
  await stopBackend();
  rmSync(dir, { recursive: true, force: true });
}
