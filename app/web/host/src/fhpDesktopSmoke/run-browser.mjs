// Attach to the private Chrome app launched by the actual Native desktop host.
// Only the fixture password goes to the real Connect form; neither Cloud Bearer goes to Chrome.
import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

const scratch = process.env.KODEX_FHP_DESKTOP_TMP;
const manifest = process.env.KODEX_FHP_FIXTURE_MANIFEST;
const record = Object.fromEntries((await readFile(manifest, 'utf8')).trim().split('\n').map(line => [
    line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1),
]));
assert.match(record.url, /^http:\/\/127\.0\.0\.1:\d+$/);
assert.ok(record.business_protocol, 'Missing fixture business protocol');
const steps = [];
async function step(name, fn) {
    const start = performance.now();
    await fn();
    steps.push(name);
    console.log(`PASS desktop ${name} (${Math.round(performance.now() - start)}ms)`);
}
async function eventually(check, label, timeout = 12_000) {
    const end = Date.now() + timeout;
    do {
        let result;
        try { result = await check(); } catch { /* start-up / navigation */ }
        if (result) return result;
        await delay(50);
    } while (Date.now() < end);
    throw Error(`Timed out: ${label}`);
}
async function cloud(path, opts = {}) {
    const headers = { ...(opts.headers || {}), Authorization: `Bearer ${record.operator}` };
    return fetch(record.url + path, { ...opts, headers, redirect: 'error', signal: AbortSignal.timeout(6000) });
}
const control = async action => {
    assert.ok(['status', 'block-list', 'release-list', 'hold-work', 'release-work', 'drop-submit', 'detach-text',
        'restore-text', 'tear-text', 'eof-state', 'before-state-error', 'after-state-error', 'slow-state'].includes(action));
    const r = await cloud(action === 'status' ? '/__fixture/status' : `/__fixture/control/${action}`,
        { method: action === 'status' ? 'GET' : 'POST' });
    assert.equal(r.status, action === 'status' ? 200 : 204);
    return r.text();
};
const status = async () => JSON.parse(await control('status'));
let ws;
try {
    const port = await eventually(async () => {
        const profile = (await readFile(join(scratch, 'profile'), 'utf8')).trim();
        return Number((await readFile(join(profile, 'DevToolsActivePort'), 'utf8')).split('\n')[0]);
    }, 'native launcher starts Chrome', 40_000);
    const tabs = await fetch(`http://127.0.0.1:${port}/json/list`).then(r => r.json());
    const tab = tabs.find(t => t.type === 'page' && t.url.startsWith('http://127.0.0.1:'));
    assert.ok(tab, 'Chrome app was not launched with the private loopback URL');
    const origin = new URL(tab.url).origin;
    ws = new WebSocket(tab.webSocketDebuggerUrl);
    await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject; });
    let id = 0;
    const pending = new Map();
    const seen = new Set();
    const wireAuth = new Set();
    const wireSecretResponse = new Set();
    const authLeaks = [];
    const protocols = new Set();
    const statuses = new Set();
    let secretHeaderLeak = false;
    let redirects = 0;
    const send = (method, params = {}) => new Promise((resolve, reject) => {
        const request = ++id;
        const timer = setTimeout(() => { pending.delete(request); reject(Error(`CDP timeout ${method}`)); }, 32_000);
        pending.set(request, m => { clearTimeout(timer); m.error ? reject(Error(`CDP failure ${method}`)) : resolve(m.result); });
        ws.send(JSON.stringify({ id: request, method, params }));
    });
    const js = async expression => {
        const r = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
        if (r.exceptionDetails) {
            const description = r.exceptionDetails.exception?.description || 'evaluation failed';
            // Do not print protocol objects, Cookie, request URL (launch ticket), or request body.
            throw Error(description.split('\n')[0].replace(/https?:\/\/[^\s]+/g, '<url>'));
        }
        return r.result.value;
    };
    ws.onmessage = ({ data }) => {
        const m = JSON.parse(data);
        if (m.id) {
            pending.get(m.id)?.(m);
            pending.delete(m.id);
        } else if (m.method === 'Runtime.bindingCalled' && m.params.name === 'fhpExternalControl') {
            const { seq, action } = JSON.parse(m.params.payload);
            control(action).catch(() => null).then(value => js(
                `globalThis.fhpControlReply(${Number(seq)}, ${JSON.stringify(value)})`)).catch(() => {});
        } else if (m.method === 'Network.requestWillBeSent') {
            const { request, requestId, redirectResponse } = m.params;
            if (request.url.startsWith(record.url + '/')) authLeaks.push('Cloud network from Chrome');
            if (request.url.startsWith(origin + '/api/')) {
                seen.add(requestId);
                if (redirectResponse) redirects++;
                const names = Object.keys(request.headers).map(h => h.toLowerCase());
                if (names.includes('authorization')) authLeaks.push('Authorization in Chrome request');
                if (names.includes('x-kodex-command-nonce') && !request.url.endsWith('/messages')) authLeaks.push('Misplaced nonce');
            }
        } else if (m.method === 'Network.responseReceived' && seen.has(m.params.requestId)) {
            const r = m.params.response;
            protocols.add(r.protocol);
            statuses.add(r.status);
            const names = Object.keys(r.headers).map(h => h.toLowerCase());
            secretHeaderLeak ||= ['authorization', 'set-cookie', 'x-kodex-command-nonce', 'location'].some(h => names.includes(h));
        } else if (m.method === 'Network.requestWillBeSentExtraInfo') {
            if (Object.keys(m.params.headers).some(h => h.toLowerCase() === 'authorization')) {
                wireAuth.add(m.params.requestId);
            }
        } else if (m.method === 'Network.responseReceivedExtraInfo') {
            const names = Object.keys(m.params.headers).map(h => h.toLowerCase());
            if (['authorization', 'set-cookie', 'x-kodex-command-nonce', 'location'].some(h => names.includes(h))) {
                wireSecretResponse.add(m.params.requestId);
            }
        }
    };
    await send('Network.enable');
    await step('real Connect Cookie, CSRF, Cloud password grant and single-use handoff', async () => {
        await eventually(() => js(`!!document.getElementById('username')`), 'Connect page');
        assert.equal(await js(`fetch('/_kodex/connect/status',{method:'POST'}).then(r=>r.status)`), 403);
        assert.equal(await js(`fetch('/api/agents/37/state').then(r=>r.status)`), 401);
        await js(`(() => {
            document.getElementById('username').value = 'fixture';
            document.getElementById('password').value = 'isolated fixture original password';
            document.getElementById('connect').requestSubmit();
        })()`);
        await eventually(() => js(`location.pathname === '/' && document.title === 'Desktop relay smoke'`), 'relay handoff');
        assert.equal(await js(`document.cookie.includes('kodex_desktop_session')`), false);
        const cookies = await send('Network.getCookies', { urls: [origin] });
        const session = cookies.cookies.find(c => c.name === 'kodex_desktop_session');
        assert.ok(session?.httpOnly && session.sameSite === 'Strict');
        assert.equal(await js(`fetch('/api/v1/auth/session').then(r=>r.json()).then(v=>v.authenticated && v.hostManagedAuth)`), true);
    });

    await send('Runtime.addBinding', { name: 'fhpExternalControl' });
    await js(`(async () => {
        const pending = new Map(); let seq = 0;
        globalThis.fhpControl = action => new Promise((resolve, reject) => {
            pending.set(++seq, [resolve, reject]); fhpExternalControl(JSON.stringify({seq, action}));
        });
        globalThis.fhpControlReply = (i, value) => {
            const pair = pending.get(i); pending.delete(i);
            value === null ? pair[1](Error('Fixture control failed')) : pair[0](value);
        };
        const stack = [];
        globalThis.fhpTests = {};
        globalThis.kotlinTest = {};
        globalThis.describe = (name, fn) => {
            stack.push(name);
            try { fn.call({timeout() {}}); } finally { stack.pop(); }
        };
        globalThis.it = (name, fn) => {
            if (stack.some(s => s.includes('BrowserFrontendFixtureSmoke'))) fhpTests[name] = fn;
        };
        globalThis.xdescribe = globalThis.xit = () => {};
        const loaded = await import('/test/Kodex-rpc-browser-client-test.mjs');
        if (!Object.keys(fhpTests).length) loaded.startUnitTests?.();
    })()`);
    for (const name of ['directoriesAndPostSse', 'explicitCommands', 'stateRecoveryAndIsolation', 'halfFrameAndOwnership', 'structuredFailures']) {
        await step(`Wasm ${name}`, () => js(`fhpTests[${JSON.stringify(name)}].call({timeout() {}})`));
    }
    await step('slow snapshot reader does not block a short query and releases upstream', async () => {
        const baseline = (await status()).stateReaders;
        await control('slow-state');
        try {
            assert.equal(await js(`(async () => {
                globalThis.slowAbort = new AbortController();
                globalThis.slowReader = (await fetch('/api/agents/37/state/changes',
                    {signal:slowAbort.signal})).body.getReader();
                const first = await slowReader.read();
                return !first.done && first.value.byteLength > 0 && first.value.byteLength < 12*1024*1024;
            })()`), true);
            await eventually(async () => (await status()).stateReaders > baseline, 'active slow Cloud reader');
            assert.equal(await js(`fetch('/api/directories/validate',{method:'POST',signal:AbortSignal.timeout(3000),
                headers:{'X-Kodex-Protocol':${JSON.stringify(record.business_protocol)},'Content-Type':'application/json'},
                body:JSON.stringify({path:'.',launchBaseDirectory:'.',environmentId:'fixture'})}).then(r=>r.status)`), 200);
        } finally {
            await js(`slowAbort?.abort()`);
            await control('restore-text');
        }
        await eventually(async () => (await status()).stateReaders === baseline, 'release slow upstream reader');
    });
    await step('real Cloud ACK loss, one handler, explicit same pair preserves 409 unknown', async () => {
        const before = await status();
        await control('hold-work');
        try {
            await control('drop-submit');
            await js(`globalThis.submitFixture = (() => {
                const headers = {'Content-Type':'application/json', 'X-Kodex-Protocol':${JSON.stringify(record.business_protocol)},
                    'X-Request-ID':crypto.randomUUID(), 'X-Kodex-Command-Nonce':Date.now()+'.'+crypto.randomUUID()};
                return () => fetch('/api/agents/${Number(record.agent)}/messages', {
                    method:'POST', headers, redirect:'error', body: JSON.stringify({content:[{type:'input_text',text:'desktop ACK fault'}]})
                }).then(async r => [r.status, await r.text(), r.headers.get('x-request-id') === headers['X-Request-ID']]);
            })()`);
            assert.equal((await js('submitFixture()'))[0], 502);
            const once = await status();
            assert.equal(once.submitAttempts, before.submitAttempts + 1);
            assert.equal(once.accepted, before.accepted + 1);
            assert.equal(once.completed, before.completed);
            const [code, data, correlated] = await js('submitFixture()');
            assert.equal(code, 409);
            assert.equal(JSON.parse(data).code, 'COMMAND_ATTEMPT_UNCONFIRMED');
            assert.equal(JSON.parse(data).effect, 'unknown');
            assert.ok(correlated);
            const duplicate = await status();
            assert.equal(duplicate.submitAttempts, before.submitAttempts + 2);
            assert.equal(duplicate.submitTailSamePair, 1);
            assert.equal(duplicate.submitHandlers, before.submitHandlers + 1);
            assert.equal(duplicate.accepted, before.accepted + 1);
        } finally { await control('release-work'); }
        await eventually(async () => (await status()).completed === before.completed + 1, 'work completion');
    });

    await step('desktop Operator SQL and direct Cloud Cookie denial', async () => {
        assert.deepEqual(await js(`(async () => {
            const schema = await fetch('/api/agent-sql/schema');
            const query = await fetch('/api/agent-sql/query',{method:'POST',
                headers:{'X-Kodex-Protocol':${JSON.stringify(record.business_protocol)},'Content-Type':'application/json'},
                body:JSON.stringify({sql:'SELECT count(*) AS n FROM agents'})});
            const metadata = await schema.json();
            const data = await query.json();
            return [schema.status, schema.headers.get('cache-control'), metadata.relations.some(v=>v.name==='agents'),
                query.status, query.headers.get('cache-control'), data.columns, data.rows.length, typeof data.elapsed_ms];
        })()`), [200, 'no-store', true, 200, 'no-store', ['n'], 1, 'number']);
        const login = await fetch(record.url + '/api/v1/auth/login', {
            method: 'POST', headers: { Origin: record.url, 'Content-Type': 'application/json' },
            body: JSON.stringify({ token: record.operator }), redirect: 'error',
        });
        assert.equal(login.status, 200);
        const cookie = login.headers.getSetCookie().map(x => x.split(';')[0]).join('; ');
        assert.ok(cookie);
        for (const [path, opts] of [
            ['/api/agent-sql/schema', {}],
            ['/api/agent-sql/query', { method: 'POST', body: '{"sql":"SELECT 1"}' }],
        ]) {
            const r = await fetch(record.url + path, { ...opts, headers: { Cookie: cookie, Origin: record.url,
                'X-Kodex-Protocol': record.business_protocol, 'Content-Type': 'application/json' }, redirect: 'error' });
            assert.equal(r.status, 403);
            assert.equal((await r.json()).code, 'SQL_REQUIRES_OPERATOR_BEARER');
        }
    });
    await step('Chrome gets no upstream 302, destination or secret response', async () => {
        const launch = await readFile(join(scratch, 'redirect-launch'), 'utf8');
        const local = new URL(launch);
        assert.ok(local.protocol === 'http:' && local.hostname === '127.0.0.1' && local.pathname === '/launch');
        await send('Page.navigate', { url: launch });
        await eventually(() => js(`document.title === 'Redirect smoke' && location.pathname === '/'`), 'redirect host launch');
        assert.deepEqual(await js(`fetch('/api/agents/37/state',{redirect:'manual'}).then(async r=>
            [r.status, r.redirected, r.headers.has('location'), r.headers.has('authorization'), await r.text()])`),
            [502, false, false, false, '']);
    });
    assert.deepEqual(authLeaks, []);
    assert.ok([...seen].every(id => !wireAuth.has(id) && !wireSecretResponse.has(id)));
    assert.equal(secretHeaderLeak, false);
    assert.equal(redirects, 0);
    assert.ok(statuses.has(409) && statuses.has(502));
    assert.deepEqual([...protocols], ['http/1.1']);
    console.log(`Desktop Chrome CDP: ${seen.size} business/session requests, ${[...protocols]}, no Cloud requests or business credentials/redirects`);
    console.log(`${steps.length}/${steps.length} desktop Chrome cases passed`);
} finally {
    ws?.close();
    await writeFile(join(scratch, 'browser-done'), '');
}
