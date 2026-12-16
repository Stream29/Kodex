// Isolated macOS front door only. Never load KODEX_SITE or application credentials.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { lstatSync, readFileSync, renameSync, writeFileSync, unlinkSync, existsSync } from 'node:fs';
import http from 'node:http';
import http2 from 'node:http2';
import https from 'node:https';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

export function endpoint(dir) {
  assert.match(dir, /^\/tmp\/kodex-ingress-[a-zA-Z0-9]+$/);
  const info = lstatSync(dir);
  assert(info.isDirectory() && info.uid === process.getuid() && !(info.mode & 0o077));
  const { port, mark, jettyPort } = JSON.parse(readFileSync(`${dir}/endpoint.json`));
  assert(Number.isInteger(port) && port >= 49152 && port <= 65535);
  if (jettyPort !== undefined) {
    assert(Number.isInteger(jettyPort) && jettyPort >= 49152 && jettyPort <= 65535 && jettyPort !== port);
  }
  assert.match(mark, /^[a-f0-9]{32}$/);
  return { dir, port, mark, jettyPort, ca: readFileSync(`${dir}/cert.pem`), servername: 'localhost' };
}

// No automatic retries. The caller keeps both transports alive across the switch.
export async function clients(site) {
  const agent = new https.Agent({ keepAlive: true, maxSockets: 1 });
  const h2 = http2.connect(`https://127.0.0.1:${site.port}`, {
    ca: site.ca, servername: site.servername, ALPNProtocols: ['h2'],
  });
  const close = () => { agent.destroy(); h2.destroy(); };
  let original;
  try {
    await once(h2, 'connect');
    assert.equal(h2.alpnProtocol, 'h2');
    const request = async (path, method = 'GET') => {
      const stream = h2.request({ ':path': path, ':method': method });
      stream.end();
      const [headers] = await once(stream, 'response');
      for await (const _ of stream) { /* consume to END_STREAM */ }
      assert.equal(stream.rstCode, 0);
      const req = https.request({
        host: '127.0.0.1', port: site.port, ca: site.ca, servername: site.servername,
        ALPNProtocols: ['http/1.1'], path, method, agent,
      });
      req.end();
      const [res] = await once(req, 'response');
      assert.equal(res.httpVersion, '1.1');
      if (original) assert(req.reusedSocket && original === res.socket, 'HTTP/1.1 reconnected');
      // Apache may close the connection after a maintenance error. Reuse is
      // mandatory for the first denied request following the open baseline.
      original = res.statusCode === 200 ? res.socket : undefined;
      for await (const _ of res) { /* consume so the same socket can be reused */ }
      assert(res.complete);
      return [[headers[':status'], headers], [res.statusCode, res.headers]];
    };
    return { h2, close, request };
  } catch (error) {
    close();
    throw error;
  }
}

export function expectOpen(replies) {
  for (const [status, headers] of replies) {
    assert.equal(status, 200);
    assert.equal(headers['x-kodex-maintenance'], undefined);
  }
}

export function expectClosed(site, replies) {
  for (const [status, headers] of replies) {
    assert.equal(status, 503);
    assert.equal(headers['x-kodex-maintenance'], site.mark);
    assert.equal(headers['cache-control'], 'no-store');
  }
}

async function fresh(site, closed) {
  const pair = await clients(site);
  try {
    // /readyz is also reachable by the local operator during a closed restart.
    const replies = await pair.request('/healthz');
    if (!closed) {
      expectOpen(replies);
      if (site.jettyPort) expectOpen(await pair.request('/readyz'));
      return;
    }
    expectClosed(site, replies);
    if (site.jettyPort) expectClosed(site, await pair.request('/readyz', 'POST'));
    expectClosed(site, await pair.request('/rpc/v1/ingress-probe', 'POST'));
    expectClosed(site, await pair.request('/agent/v1/connect'));
  } finally {
    pair.close();
  }
}

async function operate(action, site) {
  const freeze = process.env.FREEZE_ID;
  assert.match(freeze, /^[a-f0-9]{32}$/);
  const open = `${site.dir}/open`;
  const receipt = `${site.dir}/closed`;
  const proof = `${freeze}:${site.mark}:${site.port}` + (site.jettyPort ? `:${site.jettyPort}` : '');
  if (action === 'verify_open') {
    assert(!existsSync(receipt), 'closure receipt present');
    assert.equal(readFileSync(open, 'utf8'), proof, 'unverified reopen');
    await fresh(site, false);
    return;
  }
  if (action === 'close_ingress') {
    assert(!existsSync(receipt), 'previous closure not released');
    // Even a failed baseline must leave the fence in place, without a success receipt.
    let pair;
    try {
      try {
        pair = await clients(site);
        expectOpen(await pair.request('/healthz'));
      } finally {
        unlinkSync(open);
      }
      expectClosed(site, await pair.request('/healthz'));
      await fresh(site, true);
      writeFileSync(receipt, proof, { flag: 'wx', mode: 0o600 });
    } finally {
      pair?.close();
    }
    return;
  }
  assert(!existsSync(open), 'open marker present');
  assert.equal(readFileSync(receipt, 'utf8'), proof, 'unverified window');
  await fresh(site, true);
  if (action === 'verify_closed') return;
  assert.equal(action, 'reopen');
  // Check the private fixture first. Only an explicit operator call reaches this point.
  const identity = site.jettyPort && readFileSync(`${site.dir}/front-client.pem`);
  const req = site.jettyPort
    ? https.get({
      host: '127.0.0.1', port: site.jettyPort, path: '/readyz', agent: false,
      ca: readFileSync(`${site.dir}/upstream-ca.pem`), key: identity, cert: identity,
    })
    : http.get({ socketPath: `${site.dir}/backend.sock`, path: '/healthz' });
  const [res] = await once(req, 'response');
  for await (const _ of res) { /* require the entire readiness response */ }
  assert(res.complete);
  assert.equal(res.statusCode, 200);
  renameSync(receipt, open);
  try {
    await fresh(site, false);
  } catch (error) {
    renameSync(open, receipt);
    throw error;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const [, , action, dir] = process.argv;
  assert(['close_ingress', 'verify_closed', 'reopen', 'verify_open'].includes(action));
  const site = endpoint(dir);
  const timeout = setTimeout(() => {
    if (action === 'close_ingress' && existsSync(`${dir}/open`)) unlinkSync(`${dir}/open`);
    if (action === 'reopen' && existsSync(`${dir}/open`) && !existsSync(`${dir}/closed`)) {
      renameSync(`${dir}/open`, `${dir}/closed`);
    }
    process.exit(124);
  }, 12000);
  try {
    await operate(action, site);
    console.log(`${action}: verified HTTP/2 and HTTP/1.1`);
  } finally {
    clearTimeout(timeout);
  }
}
