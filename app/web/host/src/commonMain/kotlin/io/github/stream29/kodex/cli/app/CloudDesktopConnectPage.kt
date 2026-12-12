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
        #error:empty, #status:empty { display: none; }
        #error { color: #b3261e; white-space: pre-wrap; overflow-wrap: anywhere; }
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
            <button id="cancel" type="button" hidden>Cancel sign-in</button>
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
    const cancel = document.getElementById('cancel');
    const csrf = document.querySelector('meta[name="kodex-connect-csrf"]').content;
    let submitting = false;
    let working = false;
    let closed = false;
    let canceling = false;
    let attemptId = null;

    function setMessage(element, message) {
      if (element.textContent !== message) element.textContent = message;
    }

    function clearMessages() {
      setMessage(error, '');
      setMessage(status, '');
    }

    function updateControls() {
      for (const control of form.elements) {
        if (control !== cancel) control.disabled = working || submitting || closed;
      }
      cancel.disabled = submitting || closed || !working;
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

    function describe(error) {
      const chain = [];
      const seen = new Set();
      for (let entry = error; entry != null && !seen.has(entry); entry = entry.cause) {
        seen.add(entry);
        chain.push(entry.name && entry.message ? entry.name + ': ' + entry.message :
          entry.message || entry.name || String(entry));
      }
      return chain.join('; caused by ');
    }

    async function responseDiagnostic(response) {
      const requestId = response.headers.get('X-Request-Id');
      const summary = 'HTTP ' + response.status + (response.statusText ? ' ' + response.statusText : '') +
        (requestId ? '; requestId: ' + requestId : '');
      try {
        const detail = await response.text();
        return detail.trim() ? summary + ': ' + detail : summary;
      } catch (failure) {
        return summary + ': Could not read response: ' + describe(failure);
      }
    }

    async function refresh() {
      try {
        let response;
        try {
          response = await request('status');
        } catch (failure) {
          if (!submitting) setMessage(status, error.textContent ? '' :
            'Could not reach the local sign-in host: ' + describe(failure) + '. Retrying…');
          return;
        }
        if (!response.ok) {
          const detail = await responseDiagnostic(response);
          if (response.status === 403) {
            setMessage(status, 'This sign-in page is no longer active. Reopen Kodex if needed. ' + detail);
            closed = true;
            updateControls();
          } else if (!submitting && !error.textContent) {
            setMessage(status, 'Sign-in status request failed: ' + detail + '. Retrying…');
          }
          return;
        }
        let state;
        try {
          state = await response.json();
          if (!state || !['idle', 'working', 'approval', 'cancelling', 'failed', 'ready', 'finished', 'cancelled'].includes(state.phase)) {
            throw new TypeError('Expected a sign-in state object with a known phase.');
          }
          if (['working', 'approval', 'cancelling'].includes(state.phase) && typeof state.attemptId !== 'string') {
            throw new TypeError('Expected an active sign-in attempt ID.');
          }
        } catch (failure) {
          // A JSON parser can include a snippet of the raw response in its message.
          const offset = failure instanceof SyntaxError &&
            /(?:at position \d+|line \d+ column \d+)(?=\s*(?:\(|${'$'}))/i.exec(failure.message)?.[0];
          const reason = failure instanceof SyntaxError ?
            ('SyntaxError: Invalid JSON' + (offset ? ' (' + offset + ')' : '') + '.') : describe(failure);
          if (!submitting) setMessage(status, error.textContent ? '' :
            'Could not decode sign-in status (HTTP ' + response.status + '): ' + reason + ' Retrying…');
          return;
        }
        if (submitting) return; // The status may predate the current form submission.
        if (canceling) return;
        if (state.phase === 'ready' && /^\/_kodex\/connect\/relay\?ticket=[0-9a-f]{64}${'$'}/.test(state.launchPath)) {
          closed = true;
          location.replace(state.launchPath);
          return;
        }
        attemptId = state.attemptId || null;
        working = state.phase === 'working' || state.phase === 'approval' || state.phase === 'cancelling';
        const canCancel = working && state.cancellable === true;
        cancel.hidden = !canCancel;
        updateControls();
        if (state.phase === 'cancelled') {
          attemptId = null;
          clearMessages();
          approval.hidden = true;
          setMessage(code, '');
          if (verification.value) verification.value = '';
          setMessage(status, 'Sign-in canceled. You can change the backend or try again.');
          return;
        }
        approval.hidden = state.phase !== 'approval';
        setMessage(code, approval.hidden ? '' : state.userCode);
        const verificationUri = approval.hidden ? '' : state.verificationUri;
        if (verification.value !== verificationUri) verification.value = verificationUri;
        if (state.phase === 'failed') setMessage(error, state.message);
        setMessage(status, state.phase === 'failed' || error.textContent ? '' :
          state.phase === 'working' ? 'Signing in and verifying the backend…' :
          state.phase === 'cancelling' ? 'Finishing cancellation…' :
          state.phase === 'approval' ? 'Waiting for browser approval…' + (state.message ? ' ' + state.message : '') : '');
      } finally {
        if (!closed) setTimeout(refresh, 800);
      }
    }

    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (submitting || working || closed) return;
      const method = event.submitter?.value || 'password';
      clearMessages();
      cancel.hidden = true;
      const data = {backendUrl: backend.value, method};
      if (method === 'password') {
        data.username = username.value;
        data.password = password.value;
      }
      password.value = '';
      submitting = true;
      updateControls();
      try {
        const response = await request('start', data);
        if (!response.ok) {
          setMessage(error, 'Could not start sign-in: ' + await responseDiagnostic(response));
        } else {
          const accepted = await response.json();
          if (!accepted || typeof accepted.attemptId !== 'string') {
            throw new TypeError('Sign-in host accepted the request without an attempt ID.');
          }
          attemptId = accepted.attemptId;
          working = true;
          cancel.hidden = false;
          setMessage(status, 'Signing in…');
        }
      } catch (failure) {
        setMessage(error, 'Could not reach the local sign-in host: ' + describe(failure));
      } finally {
        submitting = false;
        updateControls();
      }
    });

    cancel.addEventListener('click', async () => {
      if (canceling || closed) return;
      canceling = true;
      submitting = true;
      cancel.hidden = true;
      clearMessages();
      setMessage(status, 'Canceling sign-in…');
      updateControls();
      try {
        if (!attemptId) throw new Error('No active sign-in attempt ID is available.');
        const response = await request('cancel', {attemptId});
        let cancelled = false;
        if (response.ok) setMessage(status, 'Finishing cancellation…');
        if (response.status === 409) {
          const state = await request('status');
          if (state.ok) {
            const current = await state.json();
            if (current.phase === 'ready' || current.phase === 'finished') {
              closed = true;
              if (current.phase === 'ready' && /^\/_kodex\/connect\/relay\?ticket=[0-9a-f]{64}${'$'}/.test(current.launchPath)) {
                location.replace(current.launchPath);
              }
              return;
            }
            cancelled = current.phase === 'cancelled';
          }
        }
        if (cancelled) {
          working = false;
          attemptId = null;
        } else if (response.ok) {
          working = true;
        } else if (response.status !== 409) {
          throw new Error(await responseDiagnostic(response));
        } else if (response.status === 409) {
          throw new Error(await responseDiagnostic(response));
        }
      } catch (failure) {
        setMessage(error, 'Could not cancel sign-in: ' + describe(failure));
        setMessage(status, '');
        canceling = false;
        submitting = false;
        working = true;
        cancel.hidden = false;
        updateControls();
        return;
      } finally {
        if (!closed) {
          canceling = false;
          submitting = false;
          updateControls();
          refresh();
        }
      }
    });

    refresh();
""".trimIndent()
