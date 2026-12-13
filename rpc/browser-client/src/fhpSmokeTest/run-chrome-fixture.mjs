// From Kodex root: node run-chrome-fixture.mjs MANIFEST WASM_KOTLIN_DIRECTORY XUNIT_REPORT
// Requires Node >=22, Chrome, and the existing Gradle wasm npm installation. Only loopback;
// the browser never receives the control
// token, apart from the existing one-shot test login body. No static secret or cross-origin proxy.
import { spawn } from 'node:child_process';
import { copyFile, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const [manifestFile, wasmDir, report] = process.argv.slice(2);
if (!manifestFile || !wasmDir || !report) throw Error('Expected manifest, Wasm directory and xUnit report path');
const record = Object.fromEntries((await readFile(manifestFile, 'utf8')).trimEnd().split('\n').map(line => {
    const i = line.indexOf('=');
    return [line.slice(0, i), line.slice(i + 1)];
}));
if (!/^http:\/\/127\.0\.0\.1:[0-9]+$/.test(record.url) || !record.operator) throw Error('Not an isolated fixture');
if (!record.business_protocol) throw Error('Missing fixture business protocol');
const testFile = 'Kodex-rpc-browser-client-test.mjs';
const staticDir = join(record.web_root, 'fhp03-test');
const profile = await mkdtemp(join(tmpdir(), 'fhp03-chrome-'));
const names = [
    'directoriesAndPostSse', 'droppedCommandReceipt', 'explicitCommands', 'stateRecoveryAndIsolation', 'halfFrameAndOwnership',
    'structuredFailures', 'credentialTerminalStops',
];
const results = [];
let chrome, socket;
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const bounded = async (fn, ms = 8_000) => {
    let t;
    try {
        return await Promise.race([fn, new Promise((_, reject) => {
            t = setTimeout(() => reject(Error('Timed out waiting for isolated Chrome')), ms);
        })]);
    } finally { clearTimeout(t); }
};
const xml = value => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;');
const control = async action => {
    const allowed = new Set([
        'status', 'block-list', 'release-list', 'hold-work', 'release-work', 'drop-submit', 'detach-text',
        'restore-text', 'tear-text', 'eof-state', 'before-state-error', 'after-state-error',
    ]);
    if (!allowed.has(action)) throw Error('Unknown fixture action');
    const path = action === 'status' ? action : `control/${action}`;
    const response = await fetch(`${record.url}/__fixture/${path}`, {
        method: action === 'status' ? 'GET' : 'POST',
        headers: { Authorization: `Bearer ${record.operator}` },
        redirect: 'error',
        signal: AbortSignal.timeout(6000),
    });
    if (response.status !== (action === 'status' ? 200 : 204)) throw Error('Fixture control rejected');
    return response.text();
};

try {
    await mkdir(staticDir);
    for (const entry of await readdir(wasmDir)) {
        if (/\.(?:mjs|js|wasm)$/.test(entry)) await copyFile(join(wasmDir, entry), join(staticDir, entry));
    }
    await copyFile('build/wasm/node_modules/@js-joda/core/dist/js-joda.esm.js', join(staticDir, 'js-joda.mjs'));
    chrome = spawn(process.env.CHROME_BIN || 'google-chrome', [
        '--headless', '--disable-background-networking', '--no-first-run', '--no-default-browser-check',
        '--remote-debugging-port=0', `--user-data-dir=${profile}`, 'about:blank',
    ], { stdio: 'ignore' });
    const portFile = join(profile, 'DevToolsActivePort');
    let port;
    for (let attempt = 0; attempt < 120 && !port; attempt++) {
        try { port = Number((await readFile(portFile, 'utf8')).split('\n')[0]); }
        catch { await delay(50); }
    }
    if (!port || chrome.exitCode !== null) throw Error('ChromeHeadless did not initialize');
    const info = await fetch(`http://127.0.0.1:${port}/json/list`, {signal: AbortSignal.timeout(5000)}).then(r => r.json());
    socket = new WebSocket(info.find(target => target.type === 'page').webSocketDebuggerUrl);
    await bounded(new Promise((resolve, reject) => {
        socket.addEventListener('open', resolve, { once: true });
        socket.addEventListener('error', reject, { once: true });
    }));
    let id = 0;
    const waiters = new Map();
    const send = (method, params = {}) => bounded(new Promise((resolve, reject) => {
        waiters.set(++id, { resolve, reject });
        socket.send(JSON.stringify({ id, method, params }));
    }), 32_000);
    const evaluate = async expression => {
        const response = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
        if (response.exceptionDetails) throw Error(response.exceptionDetails.exception?.description || 'Browser evaluation failed');
        return response.result.value;
    };
    const protocols = new Set();
    const requests = new Map();
    async function onControl(payload) {
        const { seq, action } = JSON.parse(payload);
        try {
            const value = await control(action);
            await evaluate(`globalThis.fhpControlReply(${Number(seq)}, ${JSON.stringify(value)})`);
        } catch {
            await evaluate(`globalThis.fhpControlReply(${Number(seq)}, null)`);
        }
    }
    socket.addEventListener('message', event => {
        const msg = JSON.parse(event.data);
        if (msg.id) {
            const waiter = waiters.get(msg.id);
            waiters.delete(msg.id);
            if (msg.error) waiter?.reject(Error(`Chrome DevTools ${msg.error.code}`));
            else waiter?.resolve(msg.result);
        } else if (msg.method === 'Runtime.bindingCalled' && msg.params.name === 'fhpExternalControl') {
            onControl(msg.params.payload).catch(() => {});
        } else if (msg.method === 'Network.requestWillBeSent' && msg.params.request.url.startsWith(`${record.url}/api/`)) {
            const headers = new Headers(msg.params.request.headers);
            const path = new URL(msg.params.request.url).pathname;
            requests.set(msg.params.requestId, { bearer: headers.has('authorization'),
                nonce: headers.has('x-kodex-command-nonce'), command: path === '/api/agents/37/messages',
                business: !path.startsWith('/api/v1/auth/'), version: headers.get('x-kodex-protocol') });
        } else if (msg.method === 'Network.responseReceived' && requests.has(msg.params.requestId)) {
            protocols.add(msg.params.response.protocol);
        }
    });
    await send('Runtime.enable');
    await send('Network.enable');
    await send('Page.navigate', { url: `${record.url}/` });
    for (let attempt = 0; attempt < 120; attempt++) {
        let sameOrigin = false;
        try { sameOrigin = await evaluate(`location.origin === ${JSON.stringify(record.url)}`); }
        catch { /* Target is navigating. */ }
        if (sameOrigin) break;
        if (attempt === 119) throw Error('Did not load fixture origin');
        await delay(50);
    }
    const loggedIn = await evaluate(`(async () => {
        const r = await fetch('/api/v1/auth/login', {
            method: 'POST', headers: {'Content-Type': 'application/json'},
            credentials: 'same-origin', body: JSON.stringify({token: ${JSON.stringify(record.operator)}}),
            redirect: 'error'
        });
        if (!r.ok) return false;
        const session = await r.json();
        return session.authenticated === true && session.business_protocol === ${JSON.stringify(record.business_protocol)};
    })()`);
    if (!loggedIn) throw Error('Standalone fixture Cookie login failed');
    await send('Runtime.addBinding', { name: 'fhpExternalControl' });
    const registered = await evaluate(`(async () => {
        globalThis.fhpProtocolVersion = ${JSON.stringify(record.business_protocol)};
        const pending = new Map();
        let seq = 0;
        globalThis.fhpControl = action => new Promise((resolve, reject) => {
            pending.set(++seq, [resolve, reject]);
            globalThis.fhpExternalControl(JSON.stringify({seq, action}));
        });
        globalThis.fhpControlReply = (i, value) => {
            const pair = pending.get(i);
            pending.delete(i);
            if (value === null) pair[1](Error('External fixture control failed'));
            else pair[0](value);
        };
        let suites = [];
        const realFetch = globalThis.fetch;
        globalThis.fhpSubmitFetches = 0;
        globalThis.fetch = (...args) => {
            if (new URL(args[0], location.origin).pathname === '/api/agents/37/messages') globalThis.fhpSubmitFetches++;
            return realFetch(...args);
        };
        globalThis.fhpTests = {};
        globalThis.kotlinTest = {};
        globalThis.describe = (name, fn) => {
            suites.push(name);
            try { fn.call({timeout() {}}); } finally { suites.pop(); }
        };
        globalThis.it = (name, fn) => {
            if (!suites.some(suite => suite.includes('BrowserFrontendFixtureSmoke'))) return;
            if (Object.hasOwn(globalThis.fhpTests, name)) throw Error('Duplicate fixture test');
            globalThis.fhpTests[name] = fn;
        };
        globalThis.xdescribe = globalThis.xit = () => {};
        const imports = document.createElement('script');
        imports.type = 'importmap';
        imports.textContent = JSON.stringify({imports: {'@js-joda/core': '/fhp03-test/js-joda.mjs'}});
        document.head.appendChild(imports);
        const loaded = await import('/fhp03-test/${testFile}');
        if (!Object.keys(globalThis.fhpTests).length) loaded.startUnitTests?.();
        return Object.keys(globalThis.fhpTests);
    })()`);
    if (registered.length !== names.length || names.some(name => !registered.includes(name))) {
        throw Error(`Fixture test registration mismatch (${JSON.stringify(registered)})`);
    }
    for (const name of names) {
        const start = Date.now();
        try {
            const dropped = name === 'droppedCommandReceipt';
            const fetches = dropped ? await evaluate('fhpSubmitFetches') : 0;
            await evaluate(`globalThis.fhpTests[${JSON.stringify(name)}].call({timeout() {}})`);
            if (dropped) {
                // One successful warmup, then exactly one JS fetch for the faulty command. The
                // Wasm test independently asserts two actual HTTP arrivals for that command.
                if ((await evaluate('fhpSubmitFetches')) !== fetches + 2) throw Error('A15 JS fetch count mismatch');
                console.log('A15 HTTP/1.1: one faulted fetch, two HTTP attempts with same nonce and request ID; one handler/accept/complete; 409, client Unconfirmed');
            }
            results.push({ name, seconds: (Date.now() - start) / 1000 });
            console.log(`PASS Wasm ChromeHeadless ${name}`);
        } catch (error) {
            results.push({ name, seconds: (Date.now() - start) / 1000, failure: error.message });
            console.error(`FAIL Wasm ChromeHeadless ${name}: ${error.message}`);
        }
    }
    if ([...requests.values()].some(item => item.bearer)) throw Error('Browser unexpectedly sent a business Bearer credential');
    if ([...requests.values()].some(item => item.nonce !== item.command)) throw Error('Browser command nonce header placement mismatch');
    if ([...requests.values()].some(item => item.business && item.version !== record.business_protocol)) throw Error('Browser business protocol header mismatch');
    if (protocols.size !== 1 || !protocols.has('http/1.1')) throw Error('Expected real HTTP/1.1 exchanges');
    console.log(`ChromeHeadless business protocol: ${[...protocols].join(',')}; direct Netty origin; ${requests.size} API requests`);
    if (results.some(row => row.failure)) process.exitCode = 1;
} finally {
    socket?.close();
    if (chrome && chrome.exitCode === null) {
        chrome.kill('SIGTERM');
        try { await bounded(new Promise(resolve => chrome.once('exit', resolve)), 5000); }
        catch { chrome.kill('SIGKILL'); }
    }
    const failures = results.filter(row => row.failure).length;
    const cases = results.map(({ name, seconds, failure }) =>
        `  <testcase classname="BrowserFrontendFixtureSmoke" name="${xml(name)}" time="${seconds}">` +
        (failure ? `<failure>${xml(failure)}</failure>` : '') + '</testcase>').join('\n');
    await writeFile(report, `<?xml version="1.0" encoding="UTF-8"?>\n` +
        `<testsuite name="BrowserFrontendFixtureSmoke" tests="${results.length}" failures="${failures}" errors="0" skipped="0">\n` +
        `${cases}\n</testsuite>\n`);
    await rm(staticDir, { recursive: true, force: true });
    await rm(profile, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
}
