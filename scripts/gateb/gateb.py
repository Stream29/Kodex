"""MacBook Gate B. No SDK, build, external configuration, launcher or existing database."""
import argparse
import base64
from contextlib import ExitStack
from datetime import datetime, timezone
import fcntl
import hashlib
from http.client import HTTPConnection, HTTPException
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import resource
import secrets
import signal
import socket
import stat
import subprocess as sp
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import time
from uuid import UUID
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from thinkpad import (ANSWER, FLASH, LIMIT, MAX_REPLY, MODELS, PROMPT, QUERY, SEARCH,
                      Stop, commands, message, phases, require, route, scopes)

HOST = "127.0.0.1"
# ef51d4149: shared CLI + NoQuestion runtime + persistent, separated by two LF.
INSTRUCTIONS = "0d2ff621186ef3d2793af51568c1ff03e6ca100da8f9ab5853fccb64d5d85bbf"
# CloudRemoteToolAdapters.createRemoteToolSet; default additionalToolSpecs is empty.
FUNCTIONS = {"spawn_terminal", "read_media"}
CONTEXT = dict(agentsHomeEnabled=False, kodexHomeEnabled=False, codexHomeEnabled=False,
               gitRootEnabled=False, workingDirectoryEnabled=False, customSources=[])
REPORT = {"instance": "macbook-local/thinkpad-ubuntu", "utc": datetime.now(timezone.utc).isoformat(),
          "stage": "arguments", "completed": [], "reserved_fen": 0, "requests": []}


def unique(pairs):
    obj = dict(pairs)
    require(len(pairs) == len(obj), "duplicate_field")
    return obj


def validate_context(text, cwd):
    require(isinstance(cwd, str) and cwd.startswith("gateb:/") and cwd.endswith("/synthetic")
            and isinstance(text, str) and text.startswith("<environment_context>")
            and "<!" not in text and "<?" not in text, "context")
    try:
        root = ET.fromstring(text)
    except ET.ParseError:
        raise Stop("context_xml") from None
    require(all(not e.attrib and not (e.tail or "").strip() and
                (not len(e) or not (e.text or "").strip()) for e in root.iter()), "context_fields")
    require([e.tag for e in root] in (["cwd", "shells", "current_date", "timezone", "current_session"],
                                     ["cwd", "current_date", "timezone", "current_session"]), "context_order")
    require(root[0].text == cwd and root[-2].text == "UTC" and
            root[-3].text == datetime.now(timezone.utc).date().isoformat(), "environment")
    require(all(not len(e) for e in (root[0], root[-2], root[-3], *root[-1])), "nested_context")
    if len(root) == 5:
        shells = [e.text for e in root[1]]
        require(shells and len(shells) == len(set(shells)) and set(shells) <= {"sh", "bash", "zsh", "python"}
                and all(e.tag == "shell" and not len(e) for e in root[1]), "shells")
    require([e.tag for e in root[-1]] == ["agent_id", "name"] and root[-1][0].text == "1"
            and not root[-1][1].text, "session_meta")


def validate_payload(case, req, cwd):
    require(isinstance(req, dict), "payload")
    if case != "session":
        sid = req.get("id")
        require(isinstance(sid, str), "search_identity")
        if "-global-" in case:
            require(sid == "global", "search_identity")
        elif sid != "agent:1":
            try:
                require(str(UUID(sid)) == sid, "search_identity")
            except ValueError:
                raise Stop("search_identity") from None
        require(type(req.get("max_output_tokens")) is int, "search_limit")
        require(req == {"model": FLASH, "reasoning": {"effort": "high"}, "settings": {},
                        "max_output_tokens": 10000,
                        "id": sid, "commands": commands(case)}, "search_payload")
        return
    require(set(req) == {"stream", "model", "reasoning", "input", "instructions", "tools", "tool_choice"}
            and req["stream"] is True and req["model"] == FLASH and req["reasoning"] == {"effort": "low"},
            "session_payload")
    require(isinstance(req["instructions"], str) and
            hashlib.sha256(req["instructions"].encode()).hexdigest() == INSTRUCTIONS, "instructions")
    parts = req["input"]
    require(isinstance(parts, list) and len(parts) == 2 and parts[-1] == message(PROMPT), "prompt")
    content = parts[0].get("content") if isinstance(parts[0], dict) else None
    require(isinstance(content, list) and len(content) == 1 and isinstance(content[0], dict), "context_message")
    text = content[0].get("text")
    require(parts[0] == message(text), "context_message")
    validate_context(text, cwd)
    require(req["tool_choice"] == "auto" and isinstance(req["tools"], list), "tool_choice")
    names = set()
    for tool in req["tools"]:
        require(isinstance(tool, dict) and isinstance(tool.get("name"), str), "tool")
        name = tool["name"]
        require(name not in names, "duplicate_tool")
        names.add(name)
        if name == "apply_patch":
            require(tool == {"type": "custom", "name": name}, "custom_tool")
        else:
            require(name in FUNCTIONS and tool.get("type") == "function" and isinstance(tool.get("parameters"), dict)
                    and isinstance(tool.get("description"), str) and type(tool.get("strict", False)) is bool
                    and set(tool) <= {"name", "type", "description", "parameters", "strict"}, "hosted_tool")
    require(names == FUNCTIONS | {"apply_patch"}, "missing_tool")


def validate_catalog(data):
    rows = json.loads(data, object_pairs_hook=unique)["data"]
    require(isinstance(rows, list), "catalog_data")
    models = {}
    for item in rows:
        model = item["id"]
        require(isinstance(model, str) and model and model == model.strip() and model not in models, "catalog_id")
        models[model] = item
    for model, name in MODELS.items():
        item = models.get(model, {})
        require(item.get("name") == name and type(item.get("context_window")) is int
                and item["context_window"] == 1048576 and type(item.get("max_output_tokens")) is int
                and item["max_output_tokens"] == 393216 and item.get("effort", {}).get("default_level") == "high"
                and item["effort"].get("supported_levels") == ["low", "high", "max"], "catalog_changed")


def validate_session(data):
    # Gate A observed full completed.output, optionally mirrored by item.done.
    # This case never accepts a tool, an extra message or a partial final snapshot.
    events = []
    completed = None
    ended = False
    for line in data.decode("utf-8").splitlines():
        if not line or line.startswith((":", "event:", "id:", "retry:")):
            continue
        require(not ended and line.startswith("data:"), "sse_frame")
        if line[5:].strip() == "[DONE]":
            require(completed is not None, "early_done")
            ended = True
            continue
        require(completed is None, "after_terminal")
        event = json.loads(line[5:], object_pairs_hook=unique)
        if event["type"] == "response.completed":
            completed = event["response"]
        else:
            events.append(event)
    require(isinstance(completed, dict) and completed.get("status") == "completed"
            and isinstance(completed.get("id"), str) and completed["id"].strip()
            and completed.get("error") is None and completed.get("incomplete_details") is None
            and completed.get("end_turn") is not False and completed.get("model", FLASH) == FLASH
            and completed.get("output_text", ANSWER) == ANSWER, "terminal")
    items = completed.get("output")
    require(isinstance(items, list) and items and all(isinstance(i, dict) for i in items)
            and all(i.get("type") == "reasoning" for i in items[:-1]), "extra_output")
    ids = [i.get("id") for i in items if i.get("id") is not None]
    require(all(isinstance(i, str) and i.strip() for i in ids) and len(ids) == len(set(ids)), "item_id")
    msg = items[-1]
    content = msg.get("content")
    require(msg.get("type") == "message" and msg.get("role") == "assistant"
            and msg.get("phase") in (None, "final_answer") and msg.get("status", "completed") == "completed"
            and isinstance(content, list) and len(content) == 1 and isinstance(content[0], dict)
            and content[0].get("type") == "output_text" and content[0].get("text") == ANSWER, "answer")
    deltas = []
    for event in events:
        kind = event["type"]
        if kind in ("response.created", "response.in_progress"):
            pending = event["response"]
            require(pending.get("id") == completed["id"] and pending.get("output", []) == []
                    and not pending.get("output_text"), "pending_output")
            continue
        if kind == "response.metadata":
            require(event.get("response_id", completed["id"]) == completed["id"], "metadata")
            continue
        index = event.get("output_index")
        require(type(index) is int and 0 <= index < len(items), "extra_slot")
        item = items[index]
        if kind in ("response.output_item.added", "response.output_item.done"):
            seen = event["item"]
            require(seen.get("id") == item.get("id") and seen.get("type") == item["type"]
                    and seen.get("role") == item.get("role"), "item_identity")
            if kind.endswith(".done"):
                require(seen == item, "item_conflict")
            elif item is msg:
                require(seen.get("content", []) in ([], content), "added_output")
            continue
        require(event.get("item_id") == item.get("id") and item.get("id"), "fragment_identity")
        if item is not msg:
            require(kind in ("response.reasoning_text.delta", "response.reasoning_text.done",
                             "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done",
                             "response.reasoning_summary_part.added", "response.reasoning_summary_part.done")
                    or kind in ("response.content_part.added", "response.content_part.done")
                    and event["part"]["type"] == "reasoning_text", "reasoning_event")
            continue
        require(type(event.get("content_index")) is int and event["content_index"] == 0, "extra_content")
        if kind == "response.output_text.delta":
            deltas.append(event["delta"])
        elif kind == "response.output_text.done":
            require(event.get("text") == ANSWER, "text_conflict")
        else:
            require(kind in ("response.content_part.added", "response.content_part.done")
                    and event["part"]["type"] == "output_text"
                    and event["part"]["text"] in (ANSWER, "" if kind.endswith(".added") else ANSWER), "part")
    require(not deltas or "".join(deltas) == ANSWER, "delta_conflict")
    usage = completed.get("usage", {})
    inp, out, total = (usage.get(k) for k in ("input_tokens", "output_tokens", "total_tokens"))
    require(all(type(n) is int for n in (inp, out, total)) and 0 < inp <= 1048576
            and 0 < out <= 1024 and inp + out == total, "usage")
    return dict(input_tokens=inp, output_tokens=out, total_tokens=total,
                ceiling_fen=(4 * inp + 20 * out + 9999) // 10000)


def ledger(stack, remaining):
    # All worktrees share one ledger. Never leave a mutable balance inside Git.
    path = Path.home() / ".kodex-deepseek-gateb-2020.fen"
    fd = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
    f = stack.enter_context(os.fdopen(fd, "r+"))
    info = os.fstat(fd)
    require(stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid()
            and info.st_nlink == 1 and not (info.st_mode & 0o077), "ledger_file")
    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    old = f.read(65536)
    require(f.read(1) == "" and (not old or old.endswith("\n")), "partial_ledger")
    from thinkpad import MAX_FEN
    balance, pending = MAX_FEN, None
    for line in old.splitlines():
        op, _, value = line.rpartition(":")
        require(value.isascii() and value.isdecimal(), "ledger_line")
        if op == "settle":
            require(pending is not None and balance <= int(value) < pending, "ledger_settle")
        else:
            require(op in ("", "hold") and int(value) <= balance, "ledger_hold")
        pending = balance if op == "hold" else None
        balance = int(value)
    require(0 <= remaining <= balance, "remaining_exceeds_ledger")

    def record(balance, op=""):
        f.write(f"{op}{balance}\n")
        f.flush()
        os.fsync(fd)
    record(remaining)
    return record


def decode_tickets(line, plan):
    tickets = json.loads(line, object_pairs_hook=unique)
    require(isinstance(tickets, dict) and set(tickets) == set(scopes(plan))
            and all(isinstance(t, str) and t.startswith("synthetic-") and len(t) == 58
                    and all(c in "0123456789abcdef" for c in t[10:]) for t in tickets.values())
            and len(set(tickets.values())) == len(tickets), "ticket_setup")
    return tickets


def connect(stack, opts, relay, plan):
    # Ship exactly this reviewed helper to Python stdin; no remote installation or listening socket.
    src = (HERE / "thinkpad.py").read_bytes()
    remote = (f"python3 -I -B -u -c 'import sys; exec(sys.stdin.buffer.read({len(src)}))' "
              f"{opts.stage} {opts.remaining_fen} --confirm-peak-rates")
    p = sp.Popen(["/usr/bin/ssh", "-T", "-a", "-x", "-oBatchMode=yes", "-oConnectTimeout=12",
                  "-oStrictHostKeyChecking=yes", "-oUpdateHostKeys=no", "-oClearAllForwardings=yes",
                  "-oServerAliveInterval=15", "-oServerAliveCountMax=2", "thinkpad-ubuntu", remote],
                 stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL, start_new_session=True)
    stack.callback(p.stdout.close)
    stack.callback(stop, p)
    stack.callback(p.stdin.close)
    require(all(stat.S_ISFIFO(os.fstat(s.fileno()).st_mode) for s in (p.stdin, p.stdout)), "private_pipe")
    p.stdin.write(src)
    p.stdin.flush()
    relay.tickets = decode_tickets(p.stdout.readline(256), plan)

    def forward(case, ticket):
        p.stdin.write(f"{case} {ticket}\n".encode("ascii"))
        p.stdin.flush()
        status, kind, body = json.loads(p.stdout.readline(2 * MAX_REPLY))
        return status, kind, base64.b64decode(body, validate=True)
    relay.forward = forward


def until(check, seconds=45):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(0.4)
    raise Stop("deadline")


class Relay(HTTPServer):
    """One upstream call at a time; charge admission even if the reply is lost."""
    stage = "closed"
    failed = None
    expected = None
    output = None
    attempts = 0

    def get_request(self):
        conn, addr = super().get_request()
        self.attempts += 1
        conn.settimeout(20)
        return conn, addr

    def handle_error(self, *args):
        self.failed = "relay_io"

    def check(self):
        if self.failed:
            raise Stop(self.failed)

    def reserve(self, stage, detail):
        self.check()
        require(stage == self.stage, "unexpected_stage")
        count, cap = LIMIT[stage]
        cost = cap // count
        rows = REPORT["requests"]
        require(sum(r["stage"] == stage for r in rows) < count, "call_cap")
        require(REPORT["reserved_fen"] + cost <= self.budget, "budget")
        REPORT["reserved_fen"] += cost
        if cost:
            self.record(self.budget - REPORT["reserved_fen"])
        row = {"stage": stage, "reserved_fen": cost, "state": "reserved", **detail}
        rows.append(row)
        return row


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        try:
            body, content_type = self.exchange()
            self.send_response(getattr(self, "status", 200))
            if hasattr(self, "turn_state"):
                self.send_header("x-codex-turn-state", self.turn_state)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except Exception as exc:
            self.server.failed = str(exc) if isinstance(exc, Stop) else type(exc).__name__
            self.send_error(400, "gate stopped")

    do_POST = do_GET

    def exchange(self):
        relay = self.server
        relay.check()
        oauth = relay.stage == "journey" and relay.synthetic and getattr(relay, "oauth_switch", False)
        if oauth:
            require("x-codex-turn-state" not in self.headers, "reused_turn_state")
            if self.path.startswith(("/oauth/", "/account/")):
                require(self.headers.get_all("Authorization") == ["Bearer access"]
                        and self.headers.get_all("ChatGPT-Account-Id") == ["account"]
                        and self.headers.get("originator"), "oauth_headers")
                if self.command == "GET":
                    return relay.journey.get(self.path), "application/json"
                require(self.path == "/oauth/responses", "oauth_endpoint")
                self.turn_state = "fixture-oauth-state"
            elif self.command == "POST":
                self.turn_state = "fixture-deepseek-state"
        if relay.stage == "journey" and relay.synthetic and self.path.startswith("/oauth/" if oauth else "/codex/"):
            import gzip
            if not oauth:
                require(self.headers.get_all("Authorization") == ["Bearer " + relay.journey.ticket], "codex_route")
            if (self.command, self.path) == ("GET", "/codex/models"):
                return relay.journey.catalog(), "application/json"
            require(self.command == "POST" and self.path in ("/codex/responses", "/oauth/responses"), "codex_endpoint")
            size = int(self.headers["Content-Length"])
            require(0 < size <= MAX_REPLY, "codex_size")
            body = self.rfile.read(size)
            if self.headers.get("Content-Encoding") == "gzip":
                body = gzip.decompress(body)
            request = json.loads(body, object_pairs_hook=unique)
            if oauth:
                self.status, mime, data = relay.journey.reply(request, oauth=True)
            else:
                self.status, mime, data = relay.journey.reply(request)
            return data, mime
        case = relay.case if relay.stage == "search" else relay.stage
        scope = "shared" if case == "journey" else route(case)
        ticket = relay.tickets[scope]
        require(self.headers.get_all("Authorization") == ["Bearer " + ticket], "local_auth")
        require(not any(h in self.headers for h in (
            "version", "originator", "ChatGPT-Account-Id", "Content-Encoding", "Transfer-Encoding"
        )), "unexpected_header")
        require(self.headers.get_all("User-Agent") == ["Kodex"], "user_agent")
        method = (self.command, self.path)
        if relay.stage == "journey":
            if method == ("GET", "/models"):
                if relay.synthetic:
                    status, kind, data = relay.forward("catalog", ticket)
                else:
                    status, kind, data = relay.journey.cached_catalog
                require(status == 200, "restart_catalog")
                validate_catalog(data)
                relay.journey.seen.append("catalog_refresh")
                return data, kind
            require(method == ("POST", "/responses") and self.headers.get_content_type() == "application/json"
                    and len(self.headers.get_all("Content-Length", [])) == 1, "journey_endpoint")
            size = int(self.headers["Content-Length"])
            require(0 < size <= MAX_REPLY, "journey_size")
            body = self.rfile.read(size)
            require(len(body) == size, "short_read")
            request = json.loads(body, object_pairs_hook=unique)
            if relay.synthetic:
                self.status, mime, data = relay.journey.reply(request)
            else:
                self.status, mime, data = relay.journey.reply(request, body)
            return data, mime
        body = b""
        if method == ("GET", "/models"):
            require(self.headers.get_all("Content-Length") in (None, ["0"]), "catalog_body")
            row = relay.reserve("catalog", {"route": scope})
        else:
            require(method in (("POST", "/responses"), ("POST", "/alpha/search")), "endpoint")
            require(len(self.headers.get_all("Content-Length", [])) == 1 and
                    self.headers.get_content_type() == "application/json", "body_headers")
            length = int(self.headers["Content-Length"])
            require(0 < length <= 131072, "request_size")
            body = self.rfile.read(length)
            require(len(body) == length, "short_read")
            req = json.loads(body.decode("utf-8"), object_pairs_hook=unique)
            validate_payload(case, req, relay.cwd)
            if self.path == "/responses":
                require(not getattr(relay, "product", False), "unexpected_session")
                row = relay.reserve("session", {"model": FLASH, "effort": "low", "route": scope})
            else:
                require(relay.expected == case, "search_default")
                relay.expected = None
                row = relay.reserve("search", {"model": FLASH, "effort": "high", "case": case, "route": scope})
        row["state"] = "outcome_unknown"
        if case == "catalog" and getattr(relay, "text_evidence", False):
            import synthetic
            status, kind, data = synthetic.local(case, ticket)
            relay.journey.cached_catalog = status, kind, data
            row["source"] = "fixture"
        elif getattr(relay, "product", False):
            status, kind, data = relay.journey.send(self.path, body, row)
            if case == "catalog":
                relay.journey.cached_catalog = status, kind, data
        else:
            status, kind, data = relay.forward(case, ticket)
        row["state"] = "reply_received"
        row["http"] = status
        require(status == 200, "upstream_http")
        require(0 < len(data) <= MAX_REPLY, "response_size")
        require(kind == ("text/event-stream" if self.path == "/responses" else "application/json"), "response_type")
        if self.path == "/models":
            validate_catalog(data)
            row["models"] = MODELS
        elif self.path == "/responses":
            row.update(validate_session(data))
        else:
            relay.output = json.loads(data, object_pairs_hook=unique)["output"].strip()
            result = json.loads(relay.output, object_pairs_hook=unique)
            require(isinstance(result, (dict, list)) and result, "empty_search")
        row["checked"] = True
        return data, kind


def free_port():
    with socket.socket() as s:
        s.bind((HOST, 0))
        return s.getsockname()[1]


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(10)
        except sp.TimeoutExpired:
            os.killpg(proc.pid, signal.SIGKILL)
            proc.wait(5)


def run(opts, stack):
    require(not opts.oauth_switch or (opts.synthetic and opts.stage == "session" and not opts.product
            and not opts.text_evidence and opts.resume_at == "media"), "oauth_switch_synthetic_session_only")
    if opts.synthetic:
        require(opts.remaining_fen is None and not opts.confirm_peak_rates and not opts.approved_gate_b,
                "synthetic_has_no_budget")
        plan = phases(opts.stage, sum(cap for _, cap in LIMIT.values()))
        REPORT.update(instance="macbook-loopback", synthetic=True, external_requests=0)
    else:
        require(opts.approved_gate_b and opts.confirm_peak_rates, "gate_b_authorization_and_rates_required")
        plan = phases(opts.stage, opts.remaining_fen)
        REPORT.update(synthetic=False)
    require(sys.platform == "darwin" and os.getuid() != 0, "mac_nonroot_required")
    os.umask(0o077)
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    for name in ("SSLKEYLOGFILE", "SSL_CERT_FILE", "SSL_CERT_DIR"):
        os.environ.pop(name, None)
    REPORT.update(stage="isolation", selection=opts.stage)
    root = Path(stack.enter_context(TemporaryDirectory(prefix="gateb-", dir="/tmp"))).resolve()
    work = root / "synthetic"
    work.mkdir()
    env = {"HOME": str(root), "TMPDIR": str(root), "KODEX_HOME": str(root / ".kodex"),
           "PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "LANG": "en_US.UTF-8", "SHELL": "/bin/sh"}
    relay = Relay((HOST, 0), Handler)
    relay.synthetic = opts.synthetic
    relay.oauth_switch = opts.oauth_switch
    relay.product = opts.product
    relay.text_evidence = opts.text_evidence
    require(not opts.text_evidence or (opts.stage == "session" and opts.resume_at in ("media", "manual", "retry")
            and (opts.product or opts.synthetic)), "text_session_only")
    require(not opts.product or opts.approved_gate_b, "authorization")
    stack.callback(relay.server_close)
    relay.cwd = "gateb:" + str(work)
    if opts.synthetic:
        import synthetic
        relay.tickets = {key: "synthetic-" + secrets.token_hex(24) for key in scopes(plan)}
        relay.forward = synthetic.local
        relay.journey = synthetic.OAuthSwitch(work) if opts.oauth_switch else synthetic.Journey(work)
        relay.record = lambda balance: None
        relay.budget = sum(cap for _, cap in LIMIT.values())
    else:
        relay.record = ledger(stack, opts.remaining_fen)
        relay.budget = opts.remaining_fen
    pg, redis, app = free_port(), free_port(), free_port()
    require(len({pg, redis, app}) == 3, "port_collision")
    base = f"http://{HOST}:{app}"
    gateway = f"http://{HOST}:{relay.server_port}"
    ports = [pg, redis, app, relay.server_port]
    profile = '(version 1)(allow default)(deny network-outbound (remote ip "*:*"))' + "".join(
        f'(allow network-outbound (remote ip "localhost:{p}"))' for p in ports)
    sandbox = ["/usr/bin/sandbox-exec", "-p", profile]
    children = []

    def check():
        relay.check()
        require(all(p.poll() is None for p in children), "service_exited")

    def call(args, data=b"", extra=None, daemon=False):
        check()
        if "--backend-url" in args:
            REPORT["last_cli"] = " ".join(a for a in args[3:5] if not a.startswith("-"))
        kw = dict(env=env | (extra or {}), cwd=work, stderr=sp.DEVNULL, start_new_session=True)
        if daemon:
            p = sp.Popen(sandbox + args, stdin=sp.PIPE, stdout=sp.DEVNULL, **kw)
            stack.callback(stop, p)
            children.append(p)
            p.stdin.write(data)
            p.stdin.close()
            return p
        if opts.synthetic:
            kw["stderr"] = sp.PIPE
        result = sp.run(sandbox + args, input=data, stdout=sp.PIPE, timeout=65, **kw)
        check()
        if opts.synthetic and result.returncode:
            detail = result.stderr.decode(errors="replace").strip()
            for value in (password, dbpass, redispass, *relay.tickets.values()):
                detail = detail.replace(value, "<redacted>")
            REPORT["diagnostic"] = detail[-450:]
        require(result.returncode == 0, "child_exit_" + str(result.returncode))
        return result.stdout

    def ready(port):
        check()
        with socket.socket() as s:
            s.settimeout(1)
            return s.connect_ex((HOST, port)) == 0

    REPORT["stage"] = "pg17"
    pg_bin = opts.pg_bin.resolve(strict=True)
    require(call([pg_bin / "postgres", "--version"]).startswith(b"postgres (PostgreSQL) 17."), "pg_version")
    password, dbpass, redispass = (secrets.token_hex(24) for _ in range(3))
    cluster = root / "pg"
    call([pg_bin / "initdb", "-D", cluster, "-U", "gateb", "-A", "scram-sha-256",
          "--pwfile=/dev/stdin", "--locale=C", "-E", "UTF8"], (dbpass + "\n").encode())
    call([pg_bin / "postgres", "-D", cluster, "-h", HOST, "-p", str(pg), "-k", root], daemon=True)
    until(lambda: ready(pg))

    def sql(statement):
        return call([pg_bin / "psql", "-XAtqw", "-v", "ON_ERROR_STOP=1", "-h", HOST, "-p", str(pg),
                     "-U", "gateb", "-d", "postgres"], statement.encode(), {"PGPASSWORD": dbpass}).strip()

    require(Path(sql("SHOW data_directory;").decode()).samefile(cluster), "foreign_pg")
    REPORT["stage"] = "redis"
    call([opts.redis.resolve(strict=True), "-"], (
        f'bind {HOST}\nport {redis}\nrequirepass {redispass}\nsave ""\nappendonly no\n'
        f'dir "{root}"\ndaemonize no\n').encode(), daemon=True)
    until(lambda: ready(redis))
    REPORT["stage"] = "backend"
    backend = [opts.java.resolve(strict=True), "-Djava.net.preferIPv4Stack=true",
               f"-Duser.home={root}", f"-Djava.io.tmpdir={root}", "-Duser.timezone=UTC",
               "-cp", opts.classpath, "io.github.stream29.kodex.app.cloudbackend.CloudBackendMainKt"]
    config = {"KODEX_PG_HOST": HOST, "KODEX_PG_PORT": str(pg), "KODEX_PG_DATABASE": "postgres",
              "KODEX_PG_USER": "gateb", "KODEX_PG_PASSWORD": dbpass, "KODEX_REDIS_PASSWORD": redispass,
              "KODEX_REDIS_URI": f"redis://{HOST}:{redis}"}
    if opts.synthetic or opts.product:
        ropass = secrets.token_hex(24)
        sql(f"CREATE ROLE gateb_ro LOGIN PASSWORD '{ropass}'; ALTER ROLE gateb_ro SET default_transaction_read_only = on;")
        config.update(KODEX_PG_RO_USER="gateb_ro", KODEX_PG_RO_PASSWORD=ropass)
    login = (password + "\n").encode()
    call(backend + ["user", "init", "--username", "gateb", "--password-stdin"], login, config)
    if opts.oauth_switch:
        backend[-1:] = ["io.github.stream29.kodex.app.cloudbackend.GateBOAuthBackend", str(relay.server_port)]
    def backend_ready():
        check()
        conn = HTTPConnection(HOST, app, timeout=2)
        try:
            conn.request("GET", "/readyz")
            return conn.getresponse().status == 200
        except (OSError, HTTPException):
            return False
        finally:
            conn.close()

    def start_backend():
        proc = call(backend + ["serve", "--insecure-http", "--host", HOST, "--port", str(app),
                              "--public-base-url", base, "--cli-release-base-url="], extra=config, daemon=True)
        until(backend_ready)
        return proc
    server = start_backend()
    cli = [opts.cli.resolve(strict=True), "--backend-url", base]

    def cmd(*args, data=b""):
        raw = call(cli + list(args), data)
        if args[:2] == ("settings", "set") and not raw.strip():
            return None
        obj = json.loads(raw)
        if isinstance(obj, dict) and "ok" in obj:
            require(obj["ok"] is True, "cli_rejected")
            return obj["result"]
        return obj

    REPORT["stage"] = "native_login"
    auth = ["--username", "gateb", "--stdin"]
    call(cli + ["config", "login", *auth], login)
    require(cmd("provider", "list")["providers"] == [], "not_empty")
    if plan != ["catalog"]:
        settings = cmd("settings", "get")
        settings["sessionTitle"]["providerId"] = None
        settings["contextSources"] = CONTEXT
        require(not settings.get("mcpServers") and not settings.get("hooks"), "external_context")
        call(cli + ["settings", "set", "--stdin"], json.dumps(settings).encode())
        verify_context(cmd("settings", "get"))
        REPORT["stage"] = "daemon"
        call(cli + ["daemon", "register", "--allow-insecure-local", "--env-id", "gateb",
                    "--name", "gateb", "--hostname", "gateb", *auth], login)
        call(cli + ["daemon", "run", "--allow-insecure-local"], daemon=True)
        until(lambda: any(r["env_name"] == "gateb" and r["status"] == "online"
                          for r in cmd("environment", "list")))
    if opts.product:
        import product
        REPORT["mode"] = "product"
        relay.tickets = {key: "synthetic-" + secrets.token_hex(24) for key in scopes(plan)}
        relay.journey = product.Journey(work, relay, REPORT, opts.resume_at)
    elif not opts.synthetic:
        REPORT["stage"] = "thinkpad_channel"
        connect(stack, opts, relay, plan)
    if opts.text_evidence:
        import product
        relay.journey = product.TextJourney(work, relay, REPORT, opts.resume_at)
    if opts.product or opts.text_evidence:
        relay.journey.normalize_title = product.title_normalizer(opts.java, opts.classpath)
    thread = Thread(target=relay.serve_forever, daemon=True)
    thread.start()
    stack.callback(thread.join)
    stack.callback(relay.shutdown)

    def add(scope, label, *caps):
        flags = [flag for capability in caps for flag in ("--capability", capability)]
        p = cmd("provider", "add-deepseek-responses", "--label", label, "--base-url", gateway,
                *flags, "--stdin", data=relay.tickets[scope].encode())
        require(p["protocol"] == "deepseek_responses" and p["baseUrl"] == gateway
                and set(p["capabilities"]) == set(caps)
                and all(t not in json.dumps(p) for t in relay.tickets.values()), "provider")
        return p["id"]

    REPORT["stage"] = relay.stage = "catalog"
    provider = add("shared", "gateb-main", "llm", "web_search")
    listing = cmd("provider", "list")
    require(listing["default_provider_id"] == provider and
            all(t not in json.dumps(listing) for t in relay.tickets.values()), "list")
    refresh = cmd("provider", "models", "refresh", provider)
    status = refresh["status"]
    require(refresh["outcome"] in ("succeeded", "cooldown") and status["source"] == "remote"
            and status["modelCount"] >= 2 and status["lastAttempt"]["succeeded"]
            and REPORT["requests"] and all(r.get("checked") for r in REPORT["requests"]), "remote_catalog")
    REPORT["completed"].append("catalog")
    relay.stage = "closed"
    if plan == ["catalog"]:
        return
    REPORT["stage"] = "create"
    settings = cmd("settings", "get")
    settings["sessionTitle"]["providerId"] = None
    call(cli + ["settings", "set", "--stdin"], json.dumps(settings).encode())
    verify_context(cmd("settings", "get"))
    do_llm = "session" in plan
    first_message = do_llm and not opts.product and not opts.text_evidence and not opts.oauth_switch
    if first_message:
        relay.stage = REPORT["stage"] = "session"
    if not opts.oauth_switch:
        result = cmd("session", "spawn", "--provider", provider, "--model", FLASH,
                     "--reasoning-effort", "low", "--cwd", "gateb:" + str(work),
                     "--request-user-input-mode", "no_question", *(["--message", PROMPT] if first_message else []))
        agent = int(result["root_agent_id"])
        require(agent == 1 and result["submitted"] == first_message, "spawn_receipt")
    if first_message:
        def committed():
            state = cmd("agent", "status", "--agent", str(agent))
            require(not state["has_error"] and state["provider_id"] == provider
                    and state["model"] == FLASH and state["reasoning_effort"] == "low", "agent_state")
            if state["running"] or REPORT["requests"][-1]["stage"] != "session":
                return False
            return sql(f"""SELECT count(*)=1 AND count(*) FILTER (WHERE type='assistant_message_final'
                AND jsonb_array_length(payload_json::jsonb->'content')=1
                AND payload_json::jsonb #>> '{{content,0,type}}'='output_text'
                AND payload_json::jsonb #>> '{{content,0,text}}'='{ANSWER}')=1
                FROM agent_commits WHERE agent_id={agent}
                AND type IN ('assistant_message_final','assistant_message_commentary');""") == b"t"

        until(committed, 80)
        require(REPORT["requests"][-1].get("checked"), "missing_usage")
        if opts.synthetic:
            require(sql(f"""SELECT count(*)=1 AND bool_and(
                payload_json::jsonb #>> '{{item,content,0,type}}'='reasoning_text' AND
                payload_json::jsonb #>> '{{item,content,0,text}}'='synthetic')
                FROM agent_commits WHERE agent_id={agent} AND type='reasoning';""") == b"t",
                "reasoning_commit")
            REPORT["completed"].append("reasoning_commit_once")
        REPORT["completed"].append("session")
        relay.stage = "closed"
    if (opts.synthetic or opts.product) and do_llm:
        def restart():
            nonlocal server
            children.remove(server)
            stop(server)
            server = start_backend()
            until(lambda: any(r["env_name"] == "gateb" and r["status"] == "online"
                              for r in cmd("environment", "list")))

        relay.stage = REPORT["stage"] = "journey"
        relay.journey.run(cmd, sql, provider, restart, until, REPORT, gateway)
        relay.check()
        relay.stage = "closed"
    if "search" not in plan:
        return
    REPORT["stage"] = "search_profile"
    standalone = add("only", "gateb-search", "web_search")
    require(standalone != provider, "same_provider")
    listing = cmd("provider", "list")
    require(all(t not in json.dumps(listing) for t in relay.tickets.values()), "search_list")
    relay.stage = "search"
    for scope, target in (("shared", provider), ("only", standalone)):
        require(cmd("provider", "routing", "--web-search", target)["webSearchProviderId"] == target, "routing")
        for is_agent in (False, True):
            use_json = is_agent == (scope == "shared")
            case = f"{scope}-{'agent' if is_agent else 'global'}-{'json' if use_json else 'q'}"
            relay.case = REPORT["stage"] = case
            args = ["--json", json.dumps(commands(case))] if use_json else ["-q", QUERY]
            relay.expected, relay.output = case, None
            text = call(cli + ["search", *(["--agent", str(agent)] if is_agent else []), *args])
            require(relay.expected is None and text.decode().strip() == relay.output, "cli_search_output")
            REPORT["completed"].append(case)
    relay.stage = "closed"
    REPORT["stage"] = "routing_off"
    before = relay.attempts
    require(not cmd("provider", "routing", "--web-search", "none").get("webSearchProviderId"), "disable")
    require(not cmd("provider", "routing").get("webSearchProviderId"), "route_readback")
    for is_agent in (False, True):
        args = ["search", *(["--agent", str(agent)] if is_agent else []), "-q", QUERY]
        rejected = sp.run(sandbox + cli + args, input=b"", stdout=sp.PIPE, stderr=sp.PIPE,
                          timeout=65, cwd=work, env=env, start_new_session=True)
        check()
        check_disabled(rejected, is_agent, before, relay.attempts)
    REPORT["completed"].append("routing_off")
    check()


def verify_context(settings):
    require(settings["sessionTitle"].get("providerId") is None, "title_enabled")
    sources = settings.get("contextSources")
    require(settings.get("mcpServers") == {} and settings.get("hooks", []) == []
            and isinstance(sources, dict) and {"customSources": [], **sources} == CONTEXT
            and all(sources[k] is False for k in CONTEXT if k != "customSources"), "context_enabled")


def check_disabled(result, agent, before, after):
    message = (b"No Web Search provider is configured." if agent else
               b"No Web Search provider is configured in Settings > Providers > Tool routing.")
    require(before == after and result.returncode > 0 and
            message in (result.stderr + result.stdout), "disabled_search")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("cli", "java", "pg-bin", "redis"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--stage", choices=("catalog", "session", "search", "all"), required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--synthetic", action="store_true", help="Loopback only; no SSH, real key or paid ledger")
    mode.add_argument("--approved-gate-b", action="store_true", help="Only after explicit approval of #12")
    parser.add_argument("--product", action="store_true", help="Forward isolated product bodies using ThinkPad")
    parser.add_argument("--text-evidence", action="store_true", help="Independent text-only consumption journey")
    parser.add_argument("--oauth-switch", action="store_true", help="Loopback OAuth/DeepSeek handoff only")
    parser.add_argument("--resume-at", choices=("media", "pro", "flash", "manual", "automatic", "retry"),
                        default="media", help="Use loopback fixtures for completed steps before this one")
    parser.add_argument("--remaining-fen", type=int)
    parser.add_argument("--confirm-peak-rates", action="store_true")
    opts = parser.parse_args()

    def interrupt(*args):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, interrupt)
    signal.signal(signal.SIGHUP, interrupt)
    try:
        with ExitStack() as stack:
            run(opts, stack)
        REPORT["stage"] = "finished"
    except BaseException as exc:
        REPORT["failure"] = str(exc) if isinstance(exc, Stop) else type(exc).__name__
        if opts.synthetic or opts.product:
            import traceback
            REPORT["location"] = [f"{Path(f.filename).name}:{f.lineno}" for f in traceback.extract_tb(exc.__traceback__)]
    if opts.synthetic:
        REPORT["simulated_reserve_fen"] = REPORT.pop("reserved_fen")
        for request in REPORT["requests"]:
            request["simulated_reserve_fen"] = request.pop("reserved_fen")
            request.pop("ceiling_fen", None)
    print(json.dumps(REPORT, ensure_ascii=True))
    return int("failure" in REPORT)


if __name__ == "__main__":
    sys.exit(main())
