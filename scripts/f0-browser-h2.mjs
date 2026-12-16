// Start a dedicated :app-cloud-backend:frontendHttpFixture first. Run this with
// the same KODEX_FHP_FIXTURE_MANIFEST. The fixture is shut down on exit.
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { createHash, randomUUID, X509Certificate } from "node:crypto";
import { once } from "node:events";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { get } from "node:http";
import { createSecureServer } from "node:http2";
import { tmpdir } from "node:os";
import { join } from "node:path";

const manifest = process.env.KODEX_FHP_FIXTURE_MANIFEST;
assert.ok(manifest, "Set KODEX_FHP_FIXTURE_MANIFEST to the private FrontendHttpFixtureMain manifest");
const fixture = Object.fromEntries((await readFile(manifest, "utf8")).trim().split("\n").map(line => {
  const i = line.indexOf("=");
  return [line.slice(0, i), line.slice(i + 1)];
}));
assert.match(fixture.url, /^http:\/\/127\.0\.0\.1:\d+$/);
assert.ok(fixture.operator && fixture.nonce && fixture.business_protocol);
const protocol = { "X-Kodex-Protocol": fixture.business_protocol };
const path = "/api/session-catalog/changes"; // G87, a Long serialized as a decimal string

async function certificate(dir) {
  const openssl = (...args) => execFileSync("openssl", args, { cwd: dir, stdio: "pipe" });
  const generate = ["req", "-newkey", "rsa:2048", "-nodes", "-subj"];
  openssl(...generate, "/CN=Disposable F0 CA", "-x509", "-days", "1", "-addext",
    "basicConstraints=critical,CA:TRUE", "-keyout", "ca.key", "-out", "ca.pem");
  openssl(...generate, "/CN=127.0.0.1", "-keyout", "server.key", "-out", "server.csr");
  await writeFile(join(dir, "extensions"), "subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth\n");
  openssl("x509", "-req", "-in", "server.csr", "-CA", "ca.pem", "-CAkey", "ca.key",
    "-set_serial", "1", "-days", "1", "-extfile", "extensions", "-out", "server.pem");
  openssl("verify", "-CAfile", "ca.pem", "server.pem");
  const cert = await readFile(join(dir, "server.pem"));
  const spki = new X509Certificate(cert).publicKey.export({ type: "spki", format: "der" });
  return { key: await readFile(join(dir, "server.key")), cert, pin: createHash("sha256").update(spki).digest("base64") };
}

// This function runs in Chrome. Observe the actual fetch, not the page navigation.
async function subscribe(path, headers) {
  const url = new URL(path, location.origin).href;
  const timing = new Promise(resolve => {
    const observer = new PerformanceObserver(list => {
      const entry = list.getEntriesByName(url).find(e => e.initiatorType === "fetch");
      if (entry) {
        observer.disconnect();
        resolve(entry.nextHopProtocol);
      }
    });
    observer.observe({ type: "resource" });
  });
  const response = await fetch(url, { headers: { ...headers, Accept: "text/event-stream" }, redirect: "error" });
  const type = response.headers.get("content-type")?.split(";")[0];
  if (response.status !== 200 || type !== "text/event-stream") throw Error(`G87: ${response.status} ${type}`);
  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let text = "";
  while (!text.includes("\n\n")) {
    const { done, value } = await reader.read();
    if (done) throw Error("G87: EOF before first snapshot");
    text += decoder.decode(value, { stream: true });
  }
  await reader.cancel();
  return { frame: text.split("\n\n")[0], nextHopProtocol: await timing, browser: navigator.userAgent };
}

async function check(dir) {
  const { key, cert, pin } = await certificate(dir);
  const login = await fetch(`${fixture.url}/api/v1/auth/login`, {
    method: "POST", redirect: "error", signal: AbortSignal.timeout(5000),
    headers: { ...protocol, Origin: fixture.url, "Content-Type": "application/json" },
    body: JSON.stringify({ token: fixture.operator }),
  });
  assert.equal(login.status, 200, "fixture login");
  const cookie = login.headers.get("set-cookie");
  assert.ok(cookie, "missing fixture session cookie");
  await login.body.cancel();

  const page = `/${randomUUID()}`;
  const { promise, resolve, reject } = Promise.withResolvers();
  const sockets = new Set();
  let alpn, chrome, exit;
  const proxy = createSecureServer({ key, cert, allowHTTP1: true }, (req, res) => {
    if (req.url === page && req.method === "GET") {
      res.writeHead(200, { "Content-Type": "text/html", "Set-Cookie": cookie, "Cache-Control": "no-store" });
      res.end(`<!doctype html><script>
        (${subscribe})(${JSON.stringify(path)}, ${JSON.stringify(protocol)})
          .catch(error => ({ error: String(error) }))
          .then(result => fetch(location.href, { method: "POST", body: JSON.stringify(result) }));
      </script>`);
    } else if (req.url === path && req.method === "GET") {
      alpn = req.socket.alpnProtocol;
      const headers = Object.fromEntries(["cookie", "sec-fetch-site", "accept", "x-kodex-protocol"]
        .filter(name => req.headers[name]).map(name => [name, req.headers[name]]));
      const upstream = get(fixture.url + path, { headers, agent: false }, response => {
        res.writeHead(response.statusCode, { "content-type": response.headers["content-type"] ?? "" });
        response.pipe(res);
      });
      upstream.on("error", error => { if (!res.destroyed) reject(error); });
      res.on("close", () => upstream.destroy());
    } else if (req.url === page && req.method === "POST") {
      let body = "";
      req.setEncoding("utf8").on("data", chunk => { body += chunk; });
      req.on("end", () => { res.end(); resolve(body); });
    } else {
      res.writeHead(404).end();
    }
  });
  proxy.on("connection", s => { sockets.add(s); s.on("close", () => sockets.delete(s)); });
  const timeout = setTimeout(() => reject(Error(`Chrome G87 timed out (ALPN=${alpn})`)), 20000);
  const interrupt = () => reject(Error("Interrupted"));
  process.once("SIGTERM", interrupt);
  process.once("SIGINT", interrupt);
  try {
    proxy.listen(0, "127.0.0.1");
    await once(proxy, "listening");
    const bin = process.platform === "darwin" ? "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" : "/usr/bin/google-chrome";
    chrome = spawn(process.env.CHROME_BIN ?? bin, [
      "--headless=new", "--no-first-run", "--no-default-browser-check", "--disable-background-networking",
      "--disable-component-update", "--disable-sync", "--no-proxy-server", "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1",
      `--user-data-dir=${join(dir, "profile")}`, `--ignore-certificate-errors-spki-list=${pin}`,
      `https://127.0.0.1:${proxy.address().port}${page}`,
    ], { stdio: "ignore" });
    chrome.once("error", reject);
    exit = new Promise(done => chrome.once("close", code => { done(); reject(Error(`Chrome exited: ${code}`)); }));
    const result = JSON.parse(await promise);
    if (result.error) throw Error(result.error);
    assert.equal(alpn, "h2", "G87 proxy ALPN");
    assert.equal(result.nextHopProtocol, "h2", "G87 Chrome Resource Timing");
    assert.equal(result.frame, `event: snapshot\ndata: ${JSON.stringify(fixture.nonce)}`);
    console.log(JSON.stringify({ path, alpn, ...result }));
  } finally {
    clearTimeout(timeout);
    proxy.close();
    for (const socket of sockets) socket.destroy();
    chrome?.kill("SIGTERM");
    const force = setTimeout(() => chrome?.kill("SIGKILL"), 5000);
    await exit;
    clearTimeout(force);
    process.off("SIGTERM", interrupt);
    process.off("SIGINT", interrupt);
  }
}

const dir = await mkdtemp(join(tmpdir(), "kodex-f0-browser-"));
try {
  await check(dir);
} finally {
  try {
    const stop = await fetch(`${fixture.url}/__fixture/control/shutdown`, {
      method: "POST", headers: { ...protocol, Authorization: `Bearer ${fixture.operator}` },
      redirect: "error", signal: AbortSignal.timeout(5000),
    });
    assert.equal(stop.status, 204, "fixture shutdown");
  } finally {
    await rm(dir, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
  }
}
