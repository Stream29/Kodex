#!/usr/bin/env python3
"""Probe two fixed Kodex endpoints; serve only fresh results on /metrics."""

import argparse
import http.client
import math
import os
import signal
import socket
import ssl
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit


ENDPOINTS = ("/healthz", "/readyz")


class TimedResponse(http.client.HTTPResponse):
    def begin(self):
        # The timestamp is taken on the first received byte, before parsing headers.
        self.fp.peek(1)
        self.first_byte = time.monotonic()
        super().begin()


def timed_out(_signum, _frame):
    raise TimeoutError("probe deadline")


def measure(origin, path, timeout, desktop_host):
    connection_type = (
        http.client.HTTPSConnection if origin.scheme == "https" else http.client.HTTPConnection
    )
    connection = connection_type(origin.hostname, origin.port, timeout=timeout)
    connection.response_class = TimedResponse
    started = time.monotonic()
    # Bound the entire DNS/connect/TLS/headers attempt, including slow-trickle responses.
    try:
        signal.setitimer(signal.ITIMER_REAL, timeout)
        if desktop_host:
            # Route directly to launchd, even when the certificate names a public
            # DNS origin. Keep Host, SNI and hostname verification on that origin.
            with socket.create_connection(("host.docker.internal", connection.port), timeout) as sock:
                connection.sock = ssl.create_default_context().wrap_socket(sock, server_hostname=origin.hostname)
        connection.request("GET", path, headers={"User-Agent": "kodex-independent-probe/1"})
        with connection.getresponse() as response:
            return response.status, response.first_byte - started
    except (OSError, http.client.HTTPException, ValueError):
        # 0 means a probe was attempted but no valid HTTP response was obtained.
        return 0, None
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        connection.close()


def metric_body(results, max_age):
    families = {
        "kodex_probe_up": ("Last fresh attempt got an HTTP 2xx.", []),
        "kodex_probe_http_status_code": ("HTTP status; 0 means no valid HTTP response.", []),
        "kodex_probe_ttfb_seconds": ("Time to first response byte; absent without an HTTP response.", []),
        "kodex_probe_last_attempt_timestamp_seconds": ("Unix time of the last fresh attempt.", []),
    }
    now = time.monotonic()
    for path, (finished, stamp, status, ttfb) in results.items():
        if now - finished >= max_age:
            continue
        values = {
            "kodex_probe_up": int(200 <= status < 300),
            "kodex_probe_http_status_code": status,
            "kodex_probe_ttfb_seconds": ttfb,
            "kodex_probe_last_attempt_timestamp_seconds": stamp,
        }
        for name, value in values.items():
            if value is not None:
                families[name][1].append(f'{name}{{endpoint="{path}"}} {value}\n')
    return "".join(
        f"# HELP {name} {description}\n# TYPE {name} gauge\n{''.join(samples)}"
        for name, (description, samples) in families.items()
    ).encode("ascii")


def positive(value):
    parsed = float(value)
    if not math.isfinite(parsed) or parsed <= 0:
        raise argparse.ArgumentTypeError("must be positive and finite")
    return parsed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default=os.environ.get("KODEX_PROBE_BASE_URL"))
    parser.add_argument("--desktop-host", action="store_true", help="Dial host.docker.internal for an HTTPS origin")
    parser.add_argument("--listen", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9115)
    parser.add_argument("--interval", type=positive, default=10)
    parser.add_argument("--timeout", type=positive, default=3)
    parser.add_argument("--max-age", type=positive, default=30)
    args = parser.parse_args()
    try:
        origin = urlsplit(args.base_url or "")
        if (
            origin.scheme not in ("http", "https") or not origin.hostname
            or origin.username is not None or origin.password is not None
            or origin.path not in ("", "/") or origin.query or origin.fragment or origin.port == 0
        ):
            raise ValueError
    except ValueError:
        parser.error("set KODEX_PROBE_BASE_URL or --base-url to an HTTP(S) origin (no credentials or path)")
    if args.desktop_host and origin.scheme != "https":
        parser.error("--desktop-host requires HTTPS")
    if args.max_age <= args.interval + 2 * args.timeout:
        parser.error("--max-age must be greater than --interval plus twice --timeout")

    results = {}
    lock = threading.Lock()

    class MetricsHandler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(3)
            super().setup()

        def do_GET(self):
            if self.path != "/metrics":
                self.send_error(404)
                return
            with lock:
                body = metric_body(results, args.max_age)
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_args):
            pass

    def terminate(_signum, _frame):
        raise SystemExit

    signal.signal(signal.SIGALRM, timed_out)
    signal.signal(signal.SIGTERM, terminate)
    with ThreadingHTTPServer((args.listen, args.port), MetricsHandler) as server:
        scraper = threading.Thread(target=server.serve_forever, daemon=True)
        scraper.start()
        try:
            while True:
                started = time.monotonic()
                for path in ENDPOINTS:
                    status, ttfb = measure(origin, path, args.timeout, args.desktop_host)
                    with lock:
                        results[path] = (time.monotonic(), time.time(), status, ttfb)
                time.sleep(max(0, args.interval - (time.monotonic() - started)))
        except KeyboardInterrupt:
            pass
        finally:
            server.shutdown()
            scraper.join()


if __name__ == "__main__":
    main()
