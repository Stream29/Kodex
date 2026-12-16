"""In-memory Gate B exercise. No sockets, SSH, environment files, services or paid requests."""
import io
import json
from pathlib import Path
from subprocess import CompletedProcess, check_output
import sys
from textwrap import dedent
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gateb as mac
import thinkpad as tp

CWD = "gateb:/tmp/synthetic"


def instructions():
    # Read the two local source files as text, never execute Kotlin or infer an allowed hash.
    src = "agent-context/src/commonMain/kotlin/io/github/stream29/kodex/agentcontext/prefix/render"
    def read(name):
        return check_output(["git", "--no-pager", "show", f"ef51d4149:{src}/{name}.kt"],
                            cwd=Path(__file__).resolve().parents[2], text=True)
    _, cli, _, persistent, _ = read("SharedKodexCliInstructionsImpl").split('"""')
    renderer = read("AgentContextPrefixRenderer")
    runtime = renderer.split("internal fun renderBuiltInSessionRuntimeInstructions", 1)[1]
    before, branches = runtime.split("when (mode)", 1)
    after = branches.split("RequestUserInputMode.NoQuestion ->", 1)[1].split("private const val SkillsIntro", 1)[0]
    lines = []
    for line in (before + after).splitlines():
        if '"' in line:
            literal = line[line.index('"'):line.rindex('"') + 1]
            lines.append(json.loads(literal.replace(r"\$", "$")))
            if not line.endswith("+"):
                lines.append("\n")
    return "\n\n".join((dedent(cli).strip(), "".join(lines).rstrip("\n"), persistent))


def session():
    date = mac.datetime.now(mac.timezone.utc).date().isoformat()
    context = (f"<environment_context><cwd>{CWD}</cwd><shells><shell>sh</shell></shells>"
               f"<current_date>{date}</current_date><timezone>UTC</timezone>"
               "<current_session><agent_id>1</agent_id><name></name></current_session></environment_context>")
    tools = [dict(type="function", name=name, parameters={"type": "object"}, description="synthetic")
             for name in ("spawn_terminal", "read_media")]
    tools.append(dict(type="custom", name="apply_patch"))
    return dict(model="deepseek-flash", reasoning={"effort": "low"}, stream=True,
                instructions=instructions(), input=[tp.message(context), tp.message(tp.PROMPT)],
                tools=tools, tool_choice="auto")


def catalog():
    return [{"id": key, "name": name, "context_window": 1048576, "max_output_tokens": 393216,
             "effort": {"default_level": "high", "supported_levels": ["low", "high", "max"]}}
            for key, name in (("deepseek-flash", "DeepSeek-V4.1-Flash"), ("deepseek-v4-pro", "DeepSeek-V4-Pro"))]


def response():
    return dict(id="resp_test", model="deepseek-flash", status="completed",
                output=[dict(type="reasoning", id="r", summary=[],
                             content=[dict(type="reasoning_text", text="synthetic")]),
                        dict(type="message", id="m", role="assistant", phase="final_answer",
                             content=[dict(type="output_text", text=tp.ANSWER)])],
                usage=dict(input_tokens=20, output_tokens=5, total_tokens=25))


def sse(*events):
    return "".join(f"event: {e['type']}\ndata: {json.dumps(e)}\n\n" for e in events).encode()


def completed(reply):
    return dict(type="response.completed", response=reply)


def stream():
    reply = response()
    thought, msg = reply["output"]
    slot = dict(item_id=thought["id"], output_index=0, content_index=0)
    return sse(dict(type="response.created", response=dict(id=reply["id"], output=[])),
               dict(type="response.output_item.added", output_index=0, item=thought | {"content": []}),
               dict(type="response.content_part.added", part=dict(type="reasoning_text", text=""), **slot),
               dict(type="response.reasoning_text.delta", delta="synthetic", **slot),
               dict(type="response.reasoning_text.done", text="synthetic", **slot),
               dict(type="response.content_part.done", part=thought["content"][0], **slot),
               dict(type="response.output_item.done", output_index=0, item=thought),
               dict(type="response.output_item.added", output_index=1, item=msg | {"content": []}),
               dict(type="response.output_text.delta", item_id="m", output_index=1, content_index=0, delta=tp.ANSWER),
               dict(type="response.output_text.done", item_id="m", output_index=1, content_index=0, text=tp.ANSWER),
               dict(type="response.output_item.done", output_index=1, item=msg), completed(reply))


def denied(action):
    try:
        action()
    except tp.Stop:
        return
    raise AssertionError("unexpected admission")


def protocol(cases, wrong=False, selection="all"):
    out = io.StringIO()
    frames = iter(cases)
    seen = []

    def read(_):
        case = next(frames, None)
        if case is None:
            return ""
        tickets = mac.decode_tickets(out.getvalue().splitlines()[0], tp.phases(selection, 430))
        ticket = tickets["only" if wrong else tp.route(case)]
        return f"{case} {ticket}\n"

    def upstream(path, body):
        seen.append(path)
        if path == "/responses":
            assert set(body) == {"model", "input", "reasoning", "stream", "max_output_tokens"}
            assert body["input"] == [tp.message(tp.PROMPT)] and body["max_output_tokens"] == 1024
        elif path == "/alpha/search":
            assert body["commands"]["search_query"] == [{"q": tp.QUERY}]
        return 200, "application/json", b"{}"

    tp.serve(selection, 430, SimpleNamespace(readline=read), out, upstream)
    assert len(seen) == len(cases)
    return json.loads(out.getvalue().splitlines()[0])


def client():
    # Use the same HTTP parser and handler as the isolated CLI; no listener required.
    relay = object.__new__(mac.Relay)
    relay.budget = 430
    relay.cwd = CWD
    relay.tickets = protocol(["catalog", "catalog", "session", *tp.SEARCH])
    charges = []
    relay.record = charges.append
    sent = []

    def forward(case, ticket):
        assert ticket == relay.tickets[tp.route(case)]
        sent.append(case)
        if case == "catalog":
            body = {"data": catalog()}
        elif case == "session":
            return 200, "text/event-stream", stream()
        else:
            body = {"output": "[1]"}
        return 200, "application/json", json.dumps(body).encode()

    relay.forward = forward

    def request(case, wrong=False):
        path, body = tp.sample(case)
        if case == "session":
            body = session()
        elif case in tp.SEARCH:
            body["id"] = "global" if "-global-" in case else "01920101-1234-7abc-8abc-123456789abc"
            relay.expected = relay.case = case
        token = relay.tickets["shared" if wrong else tp.route(case)]
        raw = b"" if body is None else json.dumps(body).encode()
        wire = (f"{'GET' if body is None else 'POST'} {path} HTTP/1.0\r\nUser-Agent: Kodex\r\n"
                f"Authorization: Bearer {token}\r\nContent-Type: application/json\r\n"
                f"Content-Length: {len(raw)}\r\n\r\n").encode() + raw
        response = bytearray()
        sock = SimpleNamespace(makefile=lambda *args: io.BytesIO(wire), sendall=response.extend)
        mac.Handler(sock, ("127.0.0.1", 0), relay)
        return response.startswith(b"HTTP/1.0 200 ")

    relay.stage = "catalog"
    assert request("catalog") and request("catalog")
    relay.stage = "session"
    assert request("session")
    relay.stage = "search"
    for case in tp.SEARCH:
        if case == "only-global-json":
            assert not request(case, wrong=True) and relay.failed == "local_auth"
            relay.failed = None  # Separate negative case; the real relay stays failed.
        assert request(case) and relay.output == "[1]"
    relay.stage = "closed"
    assert not request(tp.SEARCH[0]) and relay.failed == "case"
    assert charges == [8, 6, 4, 2, 0] and sent == ["catalog", "catalog", "session", *tp.SEARCH]


def check_inputs():
    req = session()
    mac.validate_payload("session", req, CWD)
    ctx, question = req["input"]
    xml = ctx["content"][0]["text"]
    for patch in ({"input": [question]}, {"input": [tp.message("other"), question]},
                  {"instructions": "other"}, {"instructions": None}, {"model": tp.PRO},
                  {"input": [ctx, tp.message(tp.PROMPT + "more")]}, {"input": [{"type": "input_image"}, question]},
                  {"tools": [*req["tools"], {"name": "web_search", "type": "web_search"}]},
                  {"tools": []}, {"metadata": "extra"}):
        denied(lambda: mac.validate_payload("session", req | patch, CWD))
    denied(lambda: mac.validate_payload("session", {k: v for k, v in req.items() if k != "instructions"}, CWD))
    denied(lambda: mac.validate_payload("session", req, "gateb:/other/synthetic"))
    for changed in (xml.replace("UTC", "local"), xml.replace("<name>", "<name>other"),
                    xml.replace("</shell>", "</shell><shell>sh</shell>"), xml[:-1],
                    xml.replace("<cwd>", "<cwd foo='x'>"), xml.replace("<agent_id>1", "<agent_id>2")):
        denied(lambda: mac.validate_payload("session", req | {"input": [tp.message(changed), question]}, CWD))
    settings = dict(contextSources=mac.CONTEXT, sessionTitle={}, mcpServers={}, hooks=[])
    mac.verify_context(settings)
    for patch in (dict(contextSources=mac.CONTEXT | {"gitRootEnabled": 0}), dict(hooks=[{}]),
                  dict(mcpServers={"x": {}}), dict(sessionTitle={"providerId": "x"})):
        denied(lambda: mac.verify_context(settings | patch))


def check_outputs():
    flash, pro = catalog()
    for row in (flash | {"effort": {"default_level": "high"}}, flash | {"name": "wrong"}):
        denied(lambda: mac.validate_catalog(json.dumps({"data": [row, pro]})))
    denied(lambda: mac.validate_catalog(json.dumps({"data": [flash, pro, flash]})))
    reply = response()
    _, msg = reply["output"]
    for patch in ({"id": ""}, {"model": tp.PRO}, {"error": {}}, {"usage": reply["usage"] | {"total_tokens": 26}},
                  {"output": [msg | {"role": "user"}]}, {"output": [msg, msg | {"id": "extra"}]},
                  {"output": [msg | {"content": msg["content"] * 2}]},
                  {"output": [msg | {"content": [{"type": "output_text", "text": tp.ANSWER + "!"}]}]},
                  {"output": [{"type": "function_call"}, msg]}):
        denied(lambda: mac.validate_session(sse(completed(reply | patch))))
    denied(lambda: mac.validate_session(sse(completed({k: v for k, v in reply.items() if k != "id"}))))
    denied(lambda: mac.validate_session(sse(completed(reply | {"output": [{"type": "message"}]}))))
    for extra in (dict(type="response.output_item.done", output_index=2, item=msg),
                  dict(type="response.output_text.delta", output_index=1, item_id="m", content_index=0, delta="extra"),
                  dict(type="response.output_item.done", output_index=1, item=msg | {"content": []})):
        denied(lambda: mac.validate_session(sse(extra, completed(reply))))
    denied(lambda: mac.validate_session(stream() + sse(completed(reply))))


def main():
    if not __debug__:
        raise RuntimeError("run without -O")
    denied(lambda: tp.phases("all", 429))
    denied(lambda: tp.phases("catalog", tp.MAX_FEN + 1))
    denied(lambda: protocol(["catalog"], wrong=True))
    denied(lambda: protocol(["catalog"] * 3))
    denied(lambda: protocol(["catalog", "session", "session"]))
    single = protocol(["catalog"], selection="catalog")
    assert set(single) == set(protocol(["catalog", "session"], selection="session")) == {"shared"}
    pair = protocol(["catalog", *tp.SEARCH], selection="search")
    denied(lambda: mac.decode_tickets(json.dumps(pair), ["catalog"]))
    denied(lambda: mac.decode_tickets(json.dumps(single), ["catalog", "search"]))
    denied(lambda: mac.decode_tickets(json.dumps(pair | {"only": pair["shared"]}), ["catalog", "search"]))
    check_inputs()
    check_outputs()
    _, search = tp.sample(tp.SEARCH[0])
    denied(lambda: mac.validate_payload(tp.SEARCH[0], search | {"id": "global", "extra": True}, ""))
    for agent in (False, True):
        msg = b"No Web Search provider is configured" + (b"." if agent else b" in Settings > Providers > Tool routing.")
        result = CompletedProcess([], 1, b"", msg)
        mac.check_disabled(result, agent, 7, 7)
        denied(lambda: mac.check_disabled(result, agent, 7, 8))
        denied(lambda: mac.check_disabled(result, not agent, 7, 7))
    client()
    print(f"offline: NoQuestion SHA-256 {mac.INSTRUCTIONS}; context, catalog, SSE, routes, scoped tickets, budget OK; real requests: 0")


if __name__ == "__main__":
    main()
