"""Gate B case protocol. Only the child on thinkpad-ubuntu opens the official connection."""
import base64
import json
import os
from pathlib import Path
import resource
import secrets
import signal
import socket
import stat
import sys

FLASH = "deepseek-flash"
PRO = "deepseek-v4-pro"
MODELS = {FLASH: "DeepSeek-V4.1-Flash", PRO: "DeepSeek-V4-Pro"}
QUERY = "RFC 8259 JSON syntax"
ANSWER = "GATEB_OK"
PROMPT = f"Without calling tools or browsing, reply with exactly {ANSWER} and nothing else."
MAX_FEN = 2970  # #12: 3000 fen less 30 reserved for Gate A; includes unknown outcomes.
LIMIT = {"catalog": (2, 0), "session": (1, 422), "search": (4, 8)}
SEARCH = ("shared-global-q", "shared-agent-json", "only-global-json", "only-agent-q")
MAX_REPLY = 4 * 1024 * 1024


class Stop(Exception):
    pass


def require(condition, reason):
    if not condition:
        raise Stop(reason)


def phases(selection, remaining):
    require(selection in (*LIMIT, "all"), "selection")
    plan = [s for s in LIMIT if s in ("catalog", selection) or selection == "all"]
    require(type(remaining) is int and sum(LIMIT[s][1] for s in plan) <= remaining <= MAX_FEN, "budget")
    return plan


def route(case):
    require(case in ("catalog", "session", *SEARCH), "case")
    return "only" if case.startswith("only-") else "shared"


def scopes(plan):
    return ("shared", "only") if "search" in plan else ("shared",)


def commands(case):
    require(case in SEARCH, "search_case")
    result = {"search_query": [{"q": QUERY}]}
    if case.endswith("-json"):
        result["response_length"] = "short"
    return result


def message(text):
    return {"type": "message", "role": "user", "content": [{"type": "input_text", "text": text}]}


def sample(case):
    # Never take a URL, headers, free text or a body from the forwarding channel.
    if case == "catalog":
        return "/models", None
    if case == "session":
        return "/responses", {"model": FLASH, "reasoning": {"effort": "low"}, "stream": True,
                              "input": [message(PROMPT)], "max_output_tokens": 1024}
    return "/alpha/search", {"model": FLASH, "reasoning": {"effort": "high"}, "settings": {},
                             "max_output_tokens": 10000,
                             "commands": commands(case), "id": "gateb-" + secrets.token_hex(16)}


def parse_env(text):
    values = []
    for line in text.splitlines():
        name, sep, value = line.strip().removeprefix("export ").partition("=")
        if sep and name.strip() == "DEEPSEEK_API_KEY":
            value = value.strip()
            if len(value) >= 2 and value[0] in "'\"" and value[-1] == value[0]:
                value = value[1:-1]
            values.append(value)
    require(len(values) == 1 and 12 <= len(values[0]) <= 511 and values[0].isascii()
            and all(c.isalnum() or c in "-_." for c in values[0]), "env_format")
    return values[0]


def official():
    import pwd
    from http.client import HTTPSConnection
    require(sys.platform == "linux" and os.getuid() != 0
            and socket.gethostname().lower().split(".")[0] == "thinkpad-ubuntu", "wrong_host")
    path = Path(pwd.getpwuid(os.getuid()).pw_dir) / "ACodeSpace" / "deepseek.env"
    require(path.resolve(strict=True) == path, "env_path")
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "r", encoding="utf-8") as f:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid() and info.st_size <= 65536, "env_file")
        key = parse_env(f.read(65537))

    def send(path, payload):
        headers = {"User-Agent": "Kodex", "Authorization": "Bearer " + key,
                   "Accept": "text/event-stream" if path == "/responses" else "application/json"}
        body = None
        if payload is not None:
            body = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
            headers["Content-Type"] = "application/json"
        conn = HTTPSConnection("api.deepseek.com", 443, timeout=45)
        try:
            conn.request("GET" if body is None else "POST", path, body, headers)
            reply = conn.getresponse()
            if reply.status != 200:
                return reply.status, "", b""
            data = reply.read(MAX_REPLY + 1)
            require(0 < len(data) <= MAX_REPLY and key.encode() not in data, "unsafe_reply")
            kind = reply.headers.get_content_type()
            require(kind in ("application/json", "text/event-stream"), "response_type")
            return 200, kind, data
        finally:
            conn.close()
    return send


def product(path, packed):
    """One authorized, already reserved product request. No retries, no caller-supplied host."""
    import zlib
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    signal.alarm(60)
    for name in ("SSLKEYLOGFILE", "SSL_CERT_FILE", "SSL_CERT_DIR"):
        os.environ.pop(name, None)
    require(path in ("/models", "/responses", "/alpha/search"), "path")
    body = zlib.decompress(base64.b64decode(packed, validate=True))
    if path == "/models":
        require(not body, "catalog_body")
    else:
        req = json.loads(body)
        require(req["model"] in MODELS and len(body) <= MAX_REPLY, "request")
        if path == "/alpha/search":
            require(req["commands"] in [commands(c) for c in SEARCH] and req["model"] == FLASH, "search")
        else:
            require(req["stream"] is True and not req.get("store") and
                    all(t["type"] in ("function", "custom") for t in req.get("tools", [])), "responses")
    status, kind, data = official()(path, body or None)
    print(json.dumps([status, kind, base64.b64encode(zlib.compress(data)).decode()]))


def serve(selection, remaining, source, sink, send):
    plan = phases(selection, remaining)
    tickets = {name: "synthetic-" + secrets.token_hex(24) for name in scopes(plan)}
    print(json.dumps(tickets), file=sink, flush=True)
    order = (["session"] if "session" in plan else []) + (list(SEARCH) if "search" in plan else [])
    catalogs = 0
    started = False
    while True:
        line = source.readline(160)
        if not line:
            return
        require(line.isascii() and line.endswith("\n") and line.count(" ") == 1, "frame")
        case, ticket = line[:-1].split(" ")
        scope = route(case)
        require(scope in tickets and secrets.compare_digest(tickets[scope], ticket), "ticket")
        if case == "catalog":
            require(not started and catalogs < LIMIT["catalog"][0], "catalog_cap")
            catalogs += 1
        else:
            require(catalogs and order and case == order.pop(0), "case_order")
            started = True
            count, cap = LIMIT["session" if case == "session" else "search"]
            remaining -= cap // count
            require(remaining >= 0, "budget")
        status, kind, data = send(*sample(case))
        print(json.dumps([status, kind, base64.b64encode(data).decode("ascii")]), file=sink, flush=True)
        if status != 200:
            return


def main():
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    signal.alarm(600)
    for name in ("SSLKEYLOGFILE", "SSL_CERT_FILE", "SSL_CERT_DIR"):
        os.environ.pop(name, None)
    for stream in (sys.stdin, sys.stdout):
        mode = os.fstat(stream.fileno()).st_mode
        require(stat.S_ISFIFO(mode) or stat.S_ISSOCK(mode), "pipe_required")
    _, selection, budget, confirmation = sys.argv
    require(confirmation == "--confirm-peak-rates", "rates")
    phases(selection, int(budget))
    serve(selection, int(budget), sys.stdin, sys.stdout, official())


if __name__ == "__main__":
    try:
        main()
    except BaseException:
        sys.exit(1)
