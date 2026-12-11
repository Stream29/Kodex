// Run with node --test app/web/host/src/commonTest/resources/desktop-connect-page.test.mjs.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { runInNewContext } from 'node:vm';

const page = new URL('../../commonMain/kotlin/io/github/stream29/kodex/cli/app/CloudDesktopConnectPage.kt', import.meta.url);
const source = (await readFile(page, 'utf8'))
    .match(/internal val DesktopConnectScript = """\n([\s\S]+?)\n"""\.trimIndent\(\)/)[1]
    .replace('$DesktopConnectPath', '/_kodex/connect')
    .replace("${'$'}", '$');

function fixture(fetch) {
    const elements = new Map(['connect', 'backend', 'username', 'password', 'approval', 'code', 'verification', 'status', 'error']
        .map(id => [id, { value: '', textContent: '' }]));
    const form = elements.get('connect');
    form.elements = [elements.get('password')];
    form.addEventListener = (_event, handler) => { form.submit = handler; };
    const api = runInNewContext(source.replace(/\n\s*refresh\(\);\s*$/, '\n({refresh});'), {
        fetch,
        document: {
            getElementById: id => elements.get(id),
            querySelector: () => ({ content: 'fixture-csrf' }),
        },
        setTimeout() {},
        SyntaxError, TypeError,
    });
    return {
        elements,
        refresh: api.refresh,
        submit: () => form.submit({preventDefault() {}, submitter: {value: 'password'}}),
    };
}

test('the start request displays non-400 rejections as text', async () => {
    for (const status of [400, 409, 502]) {
        const detail = '<backend detail> did not accept sign-in';
        const page = fixture(async (_target, options) => {
            assert.equal(JSON.parse(options.body).password, 'fixture-password');
            return new Response(detail, { status });
        });
        page.elements.get('password').value = 'fixture-password';
        await page.submit();
        assert.equal(page.elements.get('error').textContent, `Could not start sign-in: HTTP ${status}: ${detail}`);
        assert.equal(page.elements.get('password').value, '');
    }
});

test('polling distinguishes HTTP, JSON, and network errors', async () => {
    const httpFailure = fixture(async () => new Response('backend detail', {status: 503}));
    await httpFailure.refresh();
    assert.match(httpFailure.elements.get('status').textContent, /HTTP 503: backend detail/);

    const invalidJson = fixture(async () => new Response('{"launchPath":"private-ticket",'));
    await invalidJson.refresh();
    const diagnostic = invalidJson.elements.get('status').textContent;
    assert.match(diagnostic, /Could not decode sign-in status \(HTTP 200\): SyntaxError/);
    assert.ok(!diagnostic.includes('private-ticket'));

    const network = fixture(async () => { throw new TypeError('connection reset'); });
    await network.refresh();
    assert.match(network.elements.get('status').textContent, /Could not reach .*TypeError: connection reset/);
});

test('an inactive sign-in page shows the 403 diagnostic and stops polling', async () => {
    const page = fixture(async () => new Response('Sign-in request rejected.', { status: 403 }));
    await page.refresh();
    assert.match(page.elements.get('status').textContent, /no longer active.*HTTP 403: Sign-in request rejected/);
    assert.equal(page.elements.get('password').disabled, true);
});
