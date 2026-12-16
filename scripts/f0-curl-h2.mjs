// Launched by kodexCurlHttp2Test. Only the first TLS session may serve streams.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createSecureServer } from 'node:http2';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const dir = mkdtempSync(join(tmpdir(), 'kodex-curl-h2-'));
process.on('exit', () => rmSync(dir, { recursive: true, force: true }));
process.on('SIGTERM', () => process.exit(0));
setTimeout(() => process.exit(1), 30000).unref();
const key = join(dir, 'key.pem');
const cert = join(dir, 'cert.pem');
execFileSync('openssl', [
  'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1',
  '-nodes', '-days', '1', '-subj', '/CN=127.0.0.1', '-addext', 'subjectAltName=IP:127.0.0.1',
  '-keyout', key, '-out', cert,
]);
const server = createSecureServer({ key: readFileSync(key), cert: readFileSync(cert) });
let session, sibling;
server.on('session', current => {
  assert.equal(session, undefined, 'client opened another HTTP/2 connection');
  assert.equal(current.alpnProtocol, 'h2');
  session = current;
});
server.on('stream', (stream, headers) => {
  assert.equal(stream.session, session);
  const path = headers[':path'];
  console.error(`h2 stream ${stream.id} ${path}`);
  switch (path) {
    case '/sibling':
      sibling = stream;
      sibling.respond({ ':status': 200 });
      sibling.write('ready\n');
      break;
    case '/slow':
    case '/pending':
      // Node also emits an error when the peer uses STREAM_CLOSED rather than CANCEL.
      stream.on('error', error => {
        if (error.code !== 'ERR_HTTP2_STREAM_ERROR' || !stream.rstCode) throw error;
      });
      stream.on('close', () => {
        assert.ok(stream.rstCode > 0, `expected client reset of ${path}`);
        console.error(`h2 ${path} RST_STREAM ${stream.rstCode}`);
        sibling.write(`${path} reset\n`);
      });
      if (path === '/slow') {
        stream.respond({ ':status': 200 });
        stream.write(Buffer.alloc(4 * 1024 * 1024, 0x61));
      } else {
        // Deliberately withhold even the status line.
        sibling.write('pending\n');
      }
      break;
    case '/checkpoint':
      sibling.write('paused\n');
      stream.respond({ ':status': 200 }, { endStream: true });
      break;
    case '/finish':
      sibling.end('done\n');
      stream.respond({ ':status': 200 }, { endStream: true });
      break;
    default:
      assert.fail(`unexpected request ${path}`);
  }
});
server.listen(0, '127.0.0.1', () => {
  console.log(`${process.pid} ${server.address().port} ${cert}`);
});
