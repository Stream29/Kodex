package io.github.stream29.kodex.cli.app

private fun String.escapeConnectHtml(): String = replace("&", "&amp;")
    .replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

internal fun desktopConnectPage(backendUrl: String, csrf: String): String = """
    <!doctype html>
    <html lang="en">
    <head>
      <meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <meta name="kodex-connect-csrf" content="$csrf">
      <title>Kodex — Connect &amp; Sign In</title>
      <style>
        :root { color-scheme: light dark; font: 16px system-ui, sans-serif; }
        body { margin: 0; min-height: 100vh; display: grid; place-items: center; }
        main { box-sizing: border-box; width: min(100%, 34rem); padding: 1.5rem; }
        h1 { margin: 0 0 .75rem; }
        p { line-height: 1.45; }
        form { display: grid; gap: .8rem; }
        label { display: grid; gap: .25rem; }
        input, button { font: inherit; box-sizing: border-box; padding: .55rem; }
        input { width: 100%; }
        button { cursor: pointer; }
        .actions { display: flex; flex-wrap: wrap; gap: .5rem; }
        #code { font: bold 1.25rem monospace; }
      </style>
      <script defer src="$DesktopConnectPath/script.js"></script>
    </head>
    <body>
      <main>
        <h1>Connect &amp; Sign In</h1>
        <p>Choose your Kodex Cloud Backend. Sign in with its administrator password or approve this device in your system browser.</p>
        <form id="connect" method="post" autocomplete="off">
          <label>Backend URL
            <input id="backend" type="url" placeholder="https://kodex.example.com" maxlength="2048"
                   value="${backendUrl.escapeConnectHtml()}" required>
          </label>
          <label>Username <input id="username" type="text" maxlength="128" autocapitalize="none" spellcheck="false"></label>
          <label>Password <input id="password" type="password" maxlength="1024"></label>
          <div class="actions">
            <button type="submit" value="password">Sign in with password</button>
            <button type="submit" value="approval">Approve in browser</button>
          </div>
        </form>
        <noscript><p>JavaScript is required for local sign-in.</p></noscript>
        <p id="error" role="alert"></p>
        <p id="status" role="status"></p>
        <section id="approval" hidden>
          <p>Confirm code <strong id="code"></strong> in your browser. Keep this window open.</p>
          <label>If the browser did not open, copy this URL into your system browser:
            <input id="verification" type="text" readonly>
          </label>
        </section>
      </main>
    </body>
    </html>
""".trimIndent()

internal val DesktopConnectScript = """
    'use strict';
    const form = document.getElementById('connect');
    const backend = document.getElementById('backend');
    const username = document.getElementById('username');
    const password = document.getElementById('password');
    const approval = document.getElementById('approval');
    const code = document.getElementById('code');
    const verification = document.getElementById('verification');
    const status = document.getElementById('status');
    const error = document.getElementById('error');
    const csrf = document.querySelector('meta[name="kodex-connect-csrf"]').content;
    let submitting = false;
    let working = false;
    let closed = false;

    function setMessage(element, message) {
      if (element.textContent !== message) element.textContent = message;
    }

    function updateControls() {
      for (const control of form.elements) control.disabled = working || submitting || closed;
    }

    function request(path, data) {
      return fetch('$DesktopConnectPath/' + path, {
        method: 'POST',
        mode: 'same-origin',
        credentials: 'same-origin',
        cache: 'no-store',
        redirect: 'error',
        referrerPolicy: 'strict-origin',
        headers: {'X-Kodex-Connect-CSRF': csrf, 'Content-Type': 'application/json'},
        body: data === undefined ? undefined : JSON.stringify(data),
      });
    }

    async function refresh() {
      try {
        const response = await request('status');
        if (response.status === 403) {
          setMessage(status, 'This sign-in page is no longer active. Reopen Kodex if needed.');
          closed = true;
          updateControls();
          return;
        }
        if (!response.ok) throw new Error('Status unavailable');
        const state = await response.json();
        if (submitting) return; // The status may predate the current form submission.
        if (state.phase === 'ready' && /^\/_kodex\/connect\/relay\?ticket=[0-9a-f]{64}${'$'}/.test(state.launchPath)) {
          closed = true;
          location.replace(state.launchPath);
          return;
        }
        working = state.phase === 'working' || state.phase === 'approval';
        updateControls();
        approval.hidden = state.phase !== 'approval';
        setMessage(code, approval.hidden ? '' : state.userCode);
        const verificationUri = approval.hidden ? '' : state.verificationUri;
        if (verification.value !== verificationUri) verification.value = verificationUri;
        setMessage(status, state.phase === 'failed' ? state.message :
          state.phase === 'working' ? 'Signing in and verifying the backend…' :
          state.phase === 'approval' ? 'Waiting for browser approval…' : '');
      } catch {
        setMessage(status, 'Could not reach the local sign-in host. Retrying…');
      } finally {
        if (!closed) setTimeout(refresh, 800);
      }
    }

    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (submitting || working || closed) return;
      const method = event.submitter?.value || 'password';
      const data = {backendUrl: backend.value, method};
      if (method === 'password') {
        data.username = username.value;
        data.password = password.value;
      }
      password.value = '';
      setMessage(error, '');
      submitting = true;
      updateControls();
      try {
        const response = await request('start', data);
        if (!response.ok) {
          setMessage(error, response.status === 400 ? await response.text() : 'Could not start sign-in.');
        } else {
          working = true;
          setMessage(status, 'Signing in…');
        }
      } catch {
        setMessage(error, 'Could not reach the local sign-in host.');
      } finally {
        submitting = false;
        updateControls();
      }
    });

    refresh();
""".trimIndent()
