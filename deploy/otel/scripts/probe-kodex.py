#!/usr/bin/env python3
"""Probe two fixed Kodex endpoints and optional Redis/TLS/capacity samplers; serve fresh results on /metrics."""

import argparse
import hashlib
import http.client
import json
import math
import os
import re
import signal
import socket
import ssl
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit


ENDPOINTS = ("/healthz", "/readyz")
ORIGIN = "xiaoxin-ubuntu.tailb2d261.ts.net"
API_DISCOVERY = "kodex-api-headless.kodex.svc.cluster.local."
TLS_DIR = Path("/run/kodex-probe-tls")
TLS_ENDPOINTS = {
    "public": ("kodex.stream0.top", 443),
    "assets": ("assets.kodex.stream0.top", 443),
    "origin": (ORIGIN, 8443),
    "otlp": ("collector.kodex.svc.cluster.local", 4318),
}
CA_FILES = {"root": "origin-root.pem", "intermediate": "origin-intermediate.pem"}


def private_context(cafile):
    # Do not add either private trust domain to the system pool or to the other one.
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.hostname_checks_common_name = False
    context.load_verify_locations(cafile=TLS_DIR / cafile)
    return context


def projected_leaf(target):
    pem = (TLS_DIR / f"{target}-leaf.pem").read_text(encoding="ascii").strip()
    end = "-----END CERTIFICATE-----"
    first, separator, _ = pem.partition(end)
    return ssl.PEM_cert_to_DER_cert(first + separator)


def observe_tls(target):
    if target in CA_FILES:
        # Parse a single CA projection, never reuse this store for handshakes.
        store = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        store.load_verify_locations(cafile=TLS_DIR / CA_FILES[target])
        ca, = store.get_ca_certs()
        return {"ca_not_after_timestamp_seconds": ssl.cert_time_to_seconds(ca["notAfter"])}

    host, port = TLS_ENDPOINTS[target]
    addresses = [host]
    expected = None
    if target == "origin":
        context = private_context(CA_FILES["root"])
        expected = projected_leaf(target)
        # Direct, IPv4 k3s only: check the Service alias AND each Ready API.
        # Do not count the Service or duplicate DNS records as extra replicas.
        replicas = {addr[0] for *_, addr in socket.getaddrinfo(
            API_DISCOVERY, port, socket.AF_INET, socket.SOCK_STREAM
        )}
        if len(replicas) < 2:
            raise ValueError("insufficient Ready APIs")
        addresses.extend(sorted(replicas))
    elif target == "otlp":
        context = private_context("otlp-ca.pem")
        expected = projected_leaf(target)
    else:
        context = ssl.create_default_context()
        context.hostname_checks_common_name = False
        addresses = sorted({addr[0] for *_, addr in socket.getaddrinfo(
            host, port, type=socket.SOCK_STREAM
        )})

    expiries = []
    matches = True
    for address in addresses:
        with socket.create_connection((address, port), timeout=5) as sock:
            with context.wrap_socket(sock, server_hostname=host) as peer:
                expiries.append(ssl.cert_time_to_seconds(peer.getpeercert()["notAfter"]))
                if expected is not None and peer.getpeercert(binary_form=True) != expected:
                    matches = False

    values = {"not_after_timestamp_seconds": min(expiries)}
    if expected is not None:
        values["converged"] = int(matches)
    if target == "origin":
        values["ready_apis"] = len(replicas)
        if matches:
            # Eight big-endian uint32 gauges, exactly representable as doubles.
            digest = hashlib.sha256(expected).digest()
            for i in range(8):
                values[f"leaf_sha256_{i}"] = int.from_bytes(digest[i * 4:i * 4 + 4], "big")
    return values


def sample_tls(target, stop=None):
    # The child gets no service environment, inherited CA overrides or TLS key log.
    if stop is not None and stop.is_set():
        raise TimeoutError("TLS sample stopped")
    started = time.time()
    deadline = time.monotonic() + 5
    command = [sys.executable, "-I", "-B", "-S", __file__, "--tls-read", target]
    with subprocess.Popen(command, env={}, stdin=subprocess.DEVNULL,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as child:
        try:
            while True:
                if stop is not None and stop.is_set():
                    raise TimeoutError("TLS sample stopped")
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise subprocess.TimeoutExpired(command, 5)
                try:
                    slice_timeout = min(0.2, remaining) if stop is not None else remaining
                    output, _ = child.communicate(timeout=slice_timeout)
                    break
                except subprocess.TimeoutExpired:
                    if stop is None:
                        raise
        finally:
            if child.poll() is None:
                child.kill()
                child.wait()
        if child.returncode or time.monotonic() > deadline:
            raise ValueError("TLS sample failed")
        values = json.loads(output)
    if target == "origin":
        values["observation_start_timestamp_seconds"] = started
    return dict(values, ok=1, last_success_timestamp_seconds=time.time())


def tls_loop(stop, publish):
    samples = {}
    while not stop.is_set():
        next_round = time.monotonic() + 60
        for target in (*TLS_ENDPOINTS, *CA_FILES):
            if stop.is_set():
                return
            try:
                values = sample_tls(target, stop)
            except (OSError, subprocess.SubprocessError, ValueError):
                if stop.is_set():
                    return
                # Keep the last strictly observed expiry, never replay agreement.
                previous = samples.get(target, {})
                values = {"ok": 0, "last_success_timestamp_seconds":
                          previous.get("last_success_timestamp_seconds", 0)}
                for key in ("not_after_timestamp_seconds", "ca_not_after_timestamp_seconds"):
                    if key in previous:
                        values[key] = previous[key]
            if stop.is_set():
                return
            samples[target] = values
            families = {}
            for name, metrics in samples.items():
                for key, value in metrics.items():
                    families.setdefault(key, []).append(f'kodex_tls_{key}{{target="{name}"}} {value}\n')
            publish("".join(
                f"# TYPE kodex_tls_{key} gauge\n{''.join(lines)}"
                for key, lines in families.items()
            ).encode("ascii"))
        stop.wait(max(0, next_round - time.monotonic()))


class TimedResponse(http.client.HTTPResponse):
    def begin(self):
        # The timestamp is taken on the first received byte, before parsing headers.
        self.fp.peek(1)
        self.first_byte = time.monotonic()
        super().begin()


def timed_out(_signum, _frame):
    raise TimeoutError("probe deadline")


def measure(origin, path, timeout, desktop_host, tls_direct=False):
    connection = None
    started = time.monotonic()
    # Bound the entire DNS/connect/TLS/headers attempt, including slow-trickle responses.
    try:
        signal.setitimer(signal.ITIMER_REAL, timeout)
        if origin.scheme == "https":
            context = private_context(CA_FILES["root"]) if tls_direct else None
            connection = http.client.HTTPSConnection(origin.hostname, origin.port, timeout=timeout, context=context)
        else:
            connection = http.client.HTTPConnection(origin.hostname, origin.port, timeout=timeout)
        connection.response_class = TimedResponse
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
        if connection is not None:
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


def redis_info(payload):
    # Redis 8 returns all four requested sections in one RESP2 bulk string.
    sections = {"Memory": {}, "Stats": {}, "CPU": {}, "Errorstats": {}}
    seen = set()
    fields = None
    for line in payload.decode("ascii").split("\r\n"):
        if not line:
            continue
        if line.startswith("# "):
            section = line[2:]
            if section in seen or section not in sections:
                raise ValueError
            seen.add(section)
            fields = sections[section]
            continue
        key, _, value = line.partition(":")
        if fields is None or not key or not value or key in fields or "\n" in line or "\r" in line:
            raise ValueError
        fields[key] = value
    if seen != sections.keys():
        raise ValueError

    def number(section, key):
        raw = sections[section][key]
        if section == "CPU":
            if not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", raw) or not math.isfinite(float(raw)):
                raise ValueError
            return float(raw)
        if not raw.isdecimal():
            raise ValueError
        return int(raw)

    maximum = number("Memory", "maxmemory")
    if maximum != 256 * 1024 * 1024:
        raise ValueError
    oom = 0
    for key, value in sections["Errorstats"].items():
        if (not key.startswith("errorstat_") or key == "errorstat_ERRORSTATS_DISABLED"
                or not re.fullmatch(r"count=[0-9]+", value)):
            raise ValueError
        if key == "errorstat_OOM":
            oom = int(value[6:])
    return {
        "used_memory_bytes": number("Memory", "used_memory"),
        "maxmemory_bytes": maximum,
        "rejected_connections_total": number("Stats", "rejected_connections"),
        "evicted_keys_total": number("Stats", "evicted_keys"),
        "oom_errors_total": oom,
        "commands_total": number("Stats", "total_commands_processed"),
        "cpu_user_main_thread_seconds_total": number("CPU", "used_cpu_user_main_thread"),
        "cpu_sys_main_thread_seconds_total": number("CPU", "used_cpu_sys_main_thread"),
    }


def measure_redis(deadline, stop):
    def remaining():
        budget = deadline - time.monotonic()
        if budget <= 0 or stop.is_set():
            raise TimeoutError
        return budget

    remaining()
    with open("/run/redis-probe/password", "rb") as secret:
        password = secret.read(513)
    if not 1 <= len(password) <= 512:
        raise ValueError
    # DNS can outlive the budget. Never start a late connection or retry another address.
    remaining()
    addresses = socket.getaddrinfo("redis.kodex.svc.cluster.local.", 6379, type=socket.SOCK_STREAM)
    remaining()
    family, kind, proto, _, address = addresses[0]
    with socket.socket(family, kind, proto) as sock:
        sock.settimeout(remaining())
        sock.connect(address)
        allowance = 64 * 1024

        def send(*parts):
            request = b"*%d\r\n" % len(parts) + b"".join(
                b"$%d\r\n" % len(part) + part + b"\r\n" for part in parts
            )
            sock.settimeout(remaining())
            sock.sendall(request)

        def read_exact(size):
            nonlocal allowance
            if size > allowance:
                raise ValueError
            allowance -= size
            data = bytearray()
            while len(data) < size:
                sock.settimeout(remaining())
                chunk = sock.recv(size - len(data))
                if not chunk:
                    raise EOFError
                data.extend(chunk)
            return data

        send(b"AUTH", b"kodex_probe", password)
        if read_exact(5) != b"+OK\r\n":
            raise ValueError
        started = time.monotonic()
        send(b"PING")
        if read_exact(7) != b"+PONG\r\n":
            raise ValueError
        rtt = time.monotonic() - started
        send(b"INFO", b"memory", b"stats", b"cpu", b"errorstats")
        header = read_exact(1)
        while not header.endswith(b"\r\n") and len(header) < 8:
            header.extend(read_exact(1))
        if not re.fullmatch(rb"\$[0-9]{1,5}\r\n", header):
            raise ValueError
        payload = read_exact(int(header[1:-2]))
        if read_exact(2) != b"\r\n":
            raise ValueError
    values = redis_info(payload)
    remaining()
    values.update(up=1, ping_seconds=rtt, last_success_timestamp_seconds=time.time())
    return values


def redis_loop(stop, publish):
    while not stop.is_set():
        started = time.monotonic()
        try:
            values = measure_redis(started + 2, stop)
        except (OSError, EOFError, ValueError, LookupError):
            # Never log RESP replies or authentication material. Replace, don't merge.
            values = {"up": 0}
        finished = time.monotonic()
        body = "".join(
            f"# TYPE kodex_redis_{key} {'counter' if key.endswith('_total') else 'gauge'}\n"
            f"kodex_redis_{key} {value}\n" for key, value in values.items()
        ).encode("ascii")
        publish(finished, body)
        stop.wait(max(0, started + 15 - time.monotonic()))




class CapacitySampler:
    """Keep the last complete sample, including its original wall clock on failure."""

    def __init__(self):
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self.run, name="capacity", daemon=True)
        self.lock = threading.Lock()
        self.snapshot = b""

    def metrics(self):
        with self.lock:
            return self.snapshot

    def run(self):
        while not self.stop.is_set():
            try:
                started = time.monotonic()
                # Reject a missing mount. Same device and quota still need independent proof.
                if not os.path.ismount("/capacity"):
                    raise OSError("missing capacity mount")
                fs = os.statvfs("/capacity")
                values = {
                    "total_bytes": fs.f_blocks * fs.f_frsize,
                    "available_bytes": fs.f_bavail * fs.f_frsize,
                    "total_inodes": fs.f_files,
                    "available_inodes": fs.f_favail,
                    "observed_at_seconds": time.time(),
                }
                body = "".join(
                    f"# TYPE kodex_capacity_fs_{key} gauge\nkodex_capacity_fs_{key} {value}\n"
                    for key, value in values.items()
                ).encode("ascii")
                if time.monotonic() - started < 5:
                    with self.lock:
                        self.snapshot = body
            except (OSError, ValueError, OverflowError):
                pass
            self.stop.wait(30)


def positive(value):
    parsed = float(value)
    if not math.isfinite(parsed) or parsed <= 0:
        raise argparse.ArgumentTypeError("must be positive and finite")
    return parsed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default=os.environ.get("KODEX_PROBE_BASE_URL"))
    parser.add_argument("--desktop-host", action="store_true", help="Dial host.docker.internal for an HTTPS origin")
    parser.add_argument("--redis", action="store_true", help="Enable the k3s Redis sampler")
    parser.add_argument("--tls-direct", action="store_true", help="Observe TLS on direct k3s with public PEM projections (incompatible with kodex-l7)")
    parser.add_argument("--capacity", action="store_true", help="Sample the verified /capacity mount")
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
    if args.tls_direct and (args.desktop_host or origin.scheme != "https"
                            or (origin.hostname, origin.port) != TLS_ENDPOINTS["origin"]):
        parser.error(f"--tls-direct requires https://{ORIGIN}:8443 and no --desktop-host")
    if args.max_age <= args.interval + 2 * args.timeout:
        parser.error("--max-age must be greater than --interval plus twice --timeout")

    results = {}
    lock = threading.Lock()
    capacity = CapacitySampler() if args.capacity else None
    redis_sample = None
    tls_body = b""

    def publish_redis(finished, body):
        nonlocal redis_sample
        with lock:
            redis_sample = (finished, body)

    def publish_tls(body):
        nonlocal tls_body
        with lock:
            tls_body = body

    class MetricsHandler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(3)
            super().setup()

        def do_GET(self):
            if self.path != "/metrics":
                self.send_error(404)
                return
            with lock:
                body = metric_body(results, args.max_age) + tls_body
                if redis_sample is not None and time.monotonic() - redis_sample[0] < 30:
                    body += redis_sample[1]
            if capacity:
                body += capacity.metrics()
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
        stop = threading.Event()
        sampler = None
        tls_sampler = None
        try:
            if args.redis:
                sampler = threading.Thread(target=redis_loop, args=(stop, publish_redis), daemon=True)
                sampler.start()
            if args.tls_direct:
                tls_sampler = threading.Thread(target=tls_loop, args=(stop, publish_tls), daemon=True)
                tls_sampler.start()
            if capacity:
                capacity.thread.start()
            while True:
                started = time.monotonic()
                for path in ENDPOINTS:
                    status, ttfb = measure(origin, path, args.timeout, args.desktop_host, args.tls_direct)
                    with lock:
                        results[path] = (time.monotonic(), time.time(), status, ttfb)
                time.sleep(max(0, args.interval - (time.monotonic() - started)))
        except KeyboardInterrupt:
            pass
        finally:
            stop.set()
            if capacity:
                capacity.stop.set()
            server.shutdown()
            scraper.join(timeout=1)
            if sampler is not None and sampler.is_alive():
                sampler.join(timeout=2)
            if capacity and capacity.thread.ident is not None:
                capacity.thread.join()
            if tls_sampler is not None and tls_sampler.is_alive():
                # One in-flight child can take up to five seconds including DNS.
                tls_sampler.join(timeout=6)


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--tls-read":
        print(json.dumps(observe_tls(sys.argv[2])))
    else:
        main()
