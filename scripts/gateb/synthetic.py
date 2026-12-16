"""Deterministic loopback responses for the isolated product. No transport to a real model."""
import base64
import json
import secrets
import sys
from pathlib import Path
sys.dont_write_bytecode = True

from offline import catalog, completed, response, sse, stream
from thinkpad import FLASH, PRO, SEARCH, message, require

TITLE = "Inspect synthetic media"
READ = "Read gateb.png and report its colour."
PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
SUMMARY = "Synthetic media inspected. Retain the result and continue."
LONG = "synthetic material " * 4000
SMALL = "gpt-5.2"


def acp_peer():
    """Fixed ACP response only. Never interpret a prompt as a local command."""
    for line in sys.stdin:
        frame = json.loads(line)
        if "id" not in frame:
            continue
        method = frame["method"]
        reply = {}
        if method == "initialize":
            reply = {"protocolVersion": 1, "agentCapabilities": {"loadSession": True}}
        elif method in ("session/new", "session/load", "session/resume"):
            reply = {"sessionId": "gateb-peer"}
        elif method == "session/prompt":
            text = "\n".join(p.get("text", "") for p in frame["params"]["prompt"])
            require("ACP old work" in text and "kodex agent sql --stdin" in text, "acp_history")
            update = dict(sessionUpdate="agent_message_chunk", content=dict(type="text", text=LONG))
            print(json.dumps(dict(jsonrpc="2.0", method="session/update",
                                  params=dict(sessionId="gateb-peer", update=update))), flush=True)
            reply = {"stopReason": "end_turn"}
        print(json.dumps(dict(jsonrpc="2.0", id=frame["id"], result=reply)), flush=True)


def local(case, ticket):
    require(ticket.startswith("synthetic-"), "local_ticket")
    if case == "catalog":
        return 200, "application/json", json.dumps({"data": catalog()}).encode()
    if case == "session":
        return 200, "text/event-stream", stream()
    require(case in SEARCH, "unknown_search")
    return 200, "application/json", json.dumps({"output": json.dumps([case])}).encode()


def result(model, text=None, tool=None, *, private=None):
    reply = response()
    reply.update(model=model, id="resp_" + secrets.token_hex(8))
    thought, answer = reply["output"]
    if private:
        if model == SMALL:
            thought.pop("content")
            thought["encrypted_content"] = private
        else:
            thought["content"][0]["text"] = private
    for item in (thought, answer):
        item["id"] += reply["id"]
    if tool:
        reply["output"][-1] = tool
    else:
        answer["content"][0]["text"] = text
    events = [dict(type="response.output_item.done", output_index=i, item=item)
              for i, item in enumerate(reply["output"])]
    return 200, "text/event-stream", sse(*events, completed(reply))


def reject(overflow):
    detail = "maximum context length is 1048576 tokens" if overflow else "Invalid input format"
    error = dict(type="invalid_request_error", code="invalid_request_error", message=detail)
    return 400, "application/json", json.dumps({"error": error}).encode()


def verify_image(items, call_id="gateb_media"):
    calls = [i for i in items if i.get("call_id") == call_id]
    require([i["type"] for i in calls] == ["function_call", "function_call_output"]
            and calls[0]["name"] == "read_media", "media_pair")
    images = [p for p in calls[1]["output"] if p["type"] == "input_image"]
    require(len(images) == 1 and images[0]["image_url"] == "data:image/png;base64," + PNG
            and images[0].get("detail") == "original", "media_payload")


class Journey:
    prompt = READ
    title = TITLE
    timeout = 45

    def submission(self, step):
        return "Synthetic " + step

    def catalog(self):
        return json.dumps({"models": [dict(slug=SMALL, display_name="Small local model",
                          default_reasoning_level="low", supported_reasoning_levels=[
                              dict(effort="low", description="Low")], context_window=12000)]}).encode()

    def __init__(self, work):
        self.work = work
        self.seen = []
        self.next = "media"
        self.ticket = "synthetic-" + secrets.token_hex(24)

    def reply(self, req):
        model, items = req["model"], req["input"]
        if self.next in ("codex_replay", "acp_replay"):
            step = self.next
            texts = [p["text"] for i in items if i.get("type") == "message"
                     for p in i["content"] if isinstance(p, dict) and "text" in p]
            require(texts.count("Synthetic " + step) == 1 and "previous_response_id" not in req,
                    "cross_protocol_new_input")
            if step == "codex_replay":
                require(model == SMALL and "GATEB_resumed" in texts and LONG not in texts,
                        "deepseek_to_codex_history")
            else:
                require(model == FLASH and LONG in texts and "GATEB_codex_replay" in texts,
                        "acp_to_deepseek_history")
            self.seen.append(step)
            self.next = "idle"
            return result(model, "GATEB_" + step)
        if self.next in ("preflight", "handoff", "readback"):
            step = self.next
            marker = "Synthetic preflight" if step == "preflight" else "Synthetic handoff"
            require(model == (SMALL if step == "preflight" else FLASH), "handoff_model")
            texts = [p["text"] for item in items if item.get("type") == "message"
                     for p in item["content"] if isinstance(p, dict) and "text" in p]
            require(texts.count(marker) == 1 and LONG not in texts, "new_input_once")
            self.seen.append(step)
            if step == "handoff":
                self.next = "readback"
                return reject(True)
            sql = [t for t in texts if "kodex agent sql --stdin <<'SQL'" in t]
            require(len(sql) == 1 and not any(i.get("call_id") == "gateb_media" for i in items), "read_instruction")
            query = sql[0].split("kodex agent sql --stdin <<'SQL'\n", 1)[1].split("\nSQL", 1)[0]
            rows = self.cli("agent", "sql", "--stdin", data=query.encode())
            require(not rows["truncated"] and any(r[2] == "user_message" and READ in r[3] for r in rows["rows"])
                    and sum(r[2] == "tool_read_media" for r in rows["rows"]) == 1, "history_facts")
            media = next(r for r in rows["rows"] if r[2] == "tool_read_media")
            index, ordinal = (int(v["value"] if isinstance(v, dict) else v) for v in media[:2])
            exact = self.cli("agent", "sql", "--stdin", data=(
                "SELECT payload_json FROM agent_commits WHERE agent_id="
                f"{self.agent} AND (commit_index,ordinal)=({index},{ordinal}) AND type='tool_read_media'"
            ).encode())
            require(not exact["truncated"] and len(exact["rows"]) == 1, "media_position")
            payload = json.loads(exact["rows"][0][0])
            require(payload["call_id"] == "gateb_media" and payload["result"]["output"] == {
                "image_url": "data:image/png;base64," + PNG, "detail": "original"}, "history_media")
            self.next = "idle"
            return result(model, "GATEB_" + step)
        require(req["stream"] is True and not req.get("store") and "previous_response_id" not in req
                and "conversation" not in req and isinstance(items, list), "full_request")
        if req.get("text", {}).get("format", {}).get("name") == "session_title":
            require(model == FLASH and "title" not in self.seen and not req.get("tools")
                    and req["text"]["format"]["type"] == "json_schema"
                    and items == [message(f"User prompt:\n{READ}\n")], "title_input")
            self.seen.append("title")
            return result(model, json.dumps({"title": TITLE}))
        step = self.next
        require(model == (PRO if step == "pro" else FLASH), "model_selection")
        if step in ("manual", "automatic"):
            require(not req.get("tools") and "compacting an ongoing engineering session" in req["instructions"]
                    and items[-1]["content"][0]["text"].startswith("Summarize the conversation above"),
                    "summary_request")
            self.next = "retry" if step == "automatic" else "idle"
            self.seen.append(step)
            return result(model, SUMMARY + " " + step)
        require(any(t.get("name") == "read_media" for t in req["tools"]), "missing_read_media")
        if step == "media":
            require(message(READ) in items, "media_prompt")
            self.next = "tool_result"
            tool = dict(type="function_call", name="read_media", id="fc_gateb", call_id="gateb_media",
                        arguments=json.dumps(dict(path=str(self.work / "gateb.png"), detail="original")))
            self.seen.append(step)
            return result(model, tool=tool)
        if step in ("tool_result", "pro", "flash"):
            verify_image(items)
        elif step == "resumed":
            body = json.dumps(items)
            require(body.count("Synthetic handoff") == 1 and body.count("Synthetic resumed") == 1
                    and "GATEB_readback" in body and LONG not in body
                    and not any(i.get("call_id") == "gateb_media" for i in items), "restart_history")
        elif step == "growth":
            require("manual" in self.seen, "manual_summary_missing")
        elif step == "overflow":
            require(LONG in json.dumps(items), "missing_old_work")
            self.rejected_size = len(json.dumps(items))
            self.next = "automatic"
            self.seen.append(step)
            return reject(True)
        elif step == "retry":
            body = json.dumps(items)
            require(SUMMARY + " automatic" in body and len(body) < self.rejected_size,
                    "unreduced_window")
        elif step == "ordinary_400":
            self.seen.append(step)
            self.next = "idle"
            return reject(False)
        else:
            require(False, "unexpected_model_request")
        self.next = "idle"
        self.seen.append(step)
        return result(model, LONG if step == "growth" else "GATEB_" + step)

    def run(self, cmd, sql, provider, restart, until, report, gateway):
        (self.work / "gateb.png").write_bytes(base64.b64decode(PNG, validate=True))
        report["loopback_requests"] = self.seen
        done = report["completed"]
        settings = cmd("settings", "get")
        settings["sessionTitle"] = dict(providerId=provider, model=FLASH, reasoningEffort="low")
        cmd("settings", "set", "--stdin", data=json.dumps(settings).encode())
        require(cmd("settings", "get")["sessionTitle"]["providerId"] == provider, "title_settings")
        receipt = cmd("session", "spawn", "--provider", provider, "--model", FLASH, "--reasoning-effort", "low",
                      "--request-user-input-mode", "no_question", "--cwd", "gateb:" + str(self.work),
                      "--message", self.prompt)
        agent = int(receipt["root_agent_id"])
        self.agent = agent
        require(agent > 1 and receipt["submitted"], "media_spawn")
        target = ("--agent", str(agent))

        def ready(step, model=FLASH, expected_provider=provider):
            state = cmd("agent", "status", *target)
            if state["has_error"] and step != "ordinary_400" and not state["running"] and step in self.seen:
                report["failed_step"] = step
                report["commits"] = sql(
                    f"SELECT type FROM agent_commits WHERE agent_id={agent} ORDER BY commit_index DESC LIMIT 8"
                ).decode().splitlines()
                report["error_kinds"] = sql(
                    "SELECT DISTINCT (regexp_matches(payload_json, '[A-Za-z0-9_.]+(?:Exception|Error)', 'g'))[1] "
                    f"FROM agent_commits WHERE agent_id={agent} ORDER BY 1 LIMIT 12"
                ).decode().splitlines()
                require(False, "agent_error")
            if state["running"] or step not in self.seen:
                return False
            require(state["model"] == model and state["provider_id"] == expected_provider
                    and state["has_error"] == (step == "ordinary_400"), "turn_result")
            return True

        def submit(step, expected=None, model=FLASH, expected_provider=provider):
            report["stage"] = self.next = step
            cmd("agent", "submit", *target, "--message", self.submission(step))
            until(lambda: ready(expected or step, model, expected_provider), self.timeout)
            done.append(expected or step)

        until(lambda: ready("tool_result"), self.timeout)
        done.extend(["read_media", "tool_result"])
        until(lambda: "title" in self.seen and sql(
            f"SELECT name FROM session_catalog_view WHERE root_agent_id={agent};") == self.title.encode(), self.timeout)
        done.append("title")
        restart()
        for step, model in (("pro", PRO), ("flash", FLASH)):
            cmd("agent", "config", "set", *target, "--provider", provider, "--model", model,
                "--reasoning-effort", "low")
            until(lambda: cmd("agent", "status", *target)["model"] == model)
            submit(step, model=model)
        require(sql(f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} "
                    "AND type='tool_read_media';") == b"1", "duplicate_tool")
        done.append("restart_replay")
        report["stage"] = self.next = "manual"
        cmd("agent", "compact", *target)
        until(lambda: ready("manual") and sql(
            f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} AND type='summary_compaction';") == b"1",
            self.timeout)
        done.append("manual")
        submit("growth")
        submit("overflow", "retry")
        require(sql(f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} "
                    "AND type='summary_compaction';") == b"2", "automatic_checkpoint")
        done.append("automatic")
        self.finish(cmd, sql, agent, target, done, restart, submit, report, provider, until, gateway)

    def finish(self, cmd, sql, agent, target, done, restart, submit, report, provider, until, gateway):
        submit("ordinary_400")
        report["stage"] = "acp"
        self.cli = cmd
        cmd("acp", "client", "add", "--name", "Gate B fixture", "--id", "gateb-peer", "--env", "gateb",
            "--command", sys.executable, "--arg", str(Path(__file__).resolve()))
        cmd("agent", "config", "set", *target, "--acp-client", "gateb-peer")
        until(lambda: cmd("agent", "status", *target).get("client_config_id") == "gateb-peer")
        cmd("agent", "submit", *target, "--message", "ACP old work")
        until(lambda: sql(f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} "
                          "AND type='assistant_message_final' AND length(payload_json)>70000;") == b"2")
        done.append("deepseek_to_acp")
        report["stage"] = "codex"
        other = cmd("provider", "add-codex-api", "--label", "Gate B small", "--base-url", gateway + "/codex",
                    "--compaction", "disabled",
                    "--stdin", data=self.ticket.encode())
        original, provider = provider, other["id"]
        refresh = cmd("provider", "models", "refresh", provider)
        require(refresh["status"]["source"] == "remote" and refresh["status"]["modelCount"] == 1, "small_catalog")
        cmd("agent", "config", "set", *target, "--provider", provider, "--model", SMALL)
        until(lambda: cmd("agent", "status", *target).get("model") == SMALL)
        submit("preflight", model=SMALL, expected_provider=provider)
        done.append("acp_to_codex_sql")
        provider = original
        report["stage"] = "codex_to_deepseek"
        cmd("provider", "update", provider, "--compaction", "disabled")
        cmd("agent", "config", "set", *target, "--provider", provider, "--model", FLASH, "--reasoning-effort", "low")
        until(lambda: cmd("agent", "status", *target).get("model") == FLASH)
        restart()
        submit("handoff", "readback")
        restart()
        submit("resumed")
        cmd("agent", "config", "set", *target, "--provider", other["id"], "--model", SMALL)
        until(lambda: cmd("agent", "status", *target).get("model") == SMALL)
        submit("codex_replay", model=SMALL, expected_provider=other["id"])
        cmd("agent", "config", "set", *target, "--acp-client", "gateb-peer")
        until(lambda: cmd("agent", "status", *target).get("client_config_id") == "gateb-peer")
        cmd("agent", "submit", *target, "--message", "ACP old work after Codex")
        until(lambda: sql(f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} "
                          "AND type='assistant_message_final' AND length(payload_json)>70000;") == b"3")
        cmd("agent", "config", "set", *target, "--provider", provider, "--model", FLASH,
            "--reasoning-effort", "low")
        until(lambda: cmd("agent", "status", *target).get("model") == FLASH)
        submit("acp_replay")
        require(sql(f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} "
                    "AND type='tool_read_media';") == b"1", "replayed_tool")
        for answer in ("GATEB_preflight", "GATEB_readback", "GATEB_resumed", "GATEB_codex_replay", "GATEB_acp_replay"):
            require(sql(f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} "
                        "AND type='assistant_message_final' "
                        f"AND payload_json::jsonb #>> '{{content,0,text}}'='{answer}';") == b"1", "handoff_final")
        done.extend(["codex_to_deepseek_sql", "single_media_execution"])


class OAuthSwitch(Journey):
    steps = ("oauth_seed", "oauth_to_deepseek", "deepseek_to_oauth")

    def get(self, path):
        from urllib.parse import parse_qs, urlsplit
        url = urlsplit(path)
        if url.path == "/oauth/models":
            require(parse_qs(url.query).get("client_version"), "oauth_version")
            self.seen.append("oauth_models")
            return self.catalog()
        if path == "/account/wham/profiles/me":
            self.seen.append("oauth_profile")
            return b'{"stats":{"lifetime_tokens":0}}'
        if path == "/account/wham/rate-limit-reset-credits":
            self.seen.append("oauth_reset_credits")
            return b'{"credits":[],"available_count":0}'
        require(path == "/account/wham/usage", "account_endpoint")
        self.seen.append("oauth_usage")
        return b'{"rate_limit":{"allowed":true,"limit_reached":false}}'

    def reply(self, req, oauth=False):
        step = self.next
        require(step in self.steps and oauth == (step != self.steps[1]), "handoff_route")
        require(req["model"] == (SMALL if oauth else FLASH) and req["stream"] is True
                and req["reasoning"]["effort"] == "low", "handoff_model")
        items = req["input"]
        messages = [(item["role"], part["text"]) for item in items if item.get("type") == "message"
                    for part in item["content"] if isinstance(part, dict) and "text" in part]
        expected = []
        for name in self.steps:
            expected.append(("user", self.submission(name)))
            if name == step:
                break
            expected.append(("assistant", "GATEB_" + name))
        require([pair for pair in messages if pair in expected] == expected, "handoff_history")
        require("previous_response_id" not in req and "conversation" not in req, "handoff_cursor")
        body = json.dumps(req)
        require("private_oauth_to_deepseek" not in body, "deepseek_reasoning_replayed")
        if not oauth:
            require("private_oauth_seed" not in body and "encrypted_content" not in body
                    and not any(item.get("type") == "reasoning" for item in items), "oauth_ciphertext_replayed")
        self.seen.append(step)
        self.next = "idle"
        return result(req["model"], "GATEB_" + step, private="private_" + step)

    def run(self, cmd, sql, provider, restart, until, report, gateway):
        report.update(stage="device_login", loopback_requests=self.seen)
        login = cmd("provider", "login", "--label", "gateb-oauth")
        require(login["status"] == "committed", "login_commit")
        profiles = cmd("provider", "list")["providers"]
        oauth, = [p for p in profiles if p["protocol"] == "chatgpt_oauth"]
        require(not oauth.get("baseUrl") and oauth["id"] != provider, "oauth_profile")
        refresh = cmd("provider", "models", "refresh", oauth["id"])["status"]
        require(refresh["source"] == "remote" and refresh["modelCount"] == 1
                and "oauth_models" in self.seen, "oauth_catalog")
        report["completed"].append("oauth_login_catalog")
        receipt = cmd("session", "spawn", "--provider", oauth["id"], "--model", SMALL, "--reasoning-effort", "low",
                      "--request-user-input-mode", "no_question", "--cwd", "gateb:" + str(self.work))
        agent = int(receipt["root_agent_id"])
        require(agent == 1 and not receipt["submitted"], "oauth_session")
        target = ("--agent", str(agent))

        def ready():
            state = cmd("agent", "status", *target)
            require(not state["has_error"], "handoff_agent_error")
            return (state["provider_id"] == destination and state["model"] == model
                    and state["reasoning_effort"] == "low" and not state["running"])

        def history():
            return sql(f"""SELECT payload_json::jsonb #>> '{{content,0,text}}' FROM agent_commits
                WHERE agent_id={agent} AND type='assistant_message_final' ORDER BY commit_index,ordinal"""
                       ).decode().splitlines()

        answers = []
        for index, step in enumerate(self.steps):
            report["stage"] = step
            destination, model = (provider, FLASH) if index == 1 else (oauth["id"], SMALL)
            if index:
                cmd("agent", "config", "set", *target, "--provider", destination, "--model", model,
                    "--reasoning-effort", "low")
            until(ready)
            self.next = step
            cmd("agent", "submit", *target, "--message", self.submission(step))
            answers.append("GATEB_" + step)
            until(lambda: ready() and step in self.seen and history() == answers, self.timeout)
            report["completed"].append(step)
        report["stage"] = "oauth_restart"
        restart()
        until(ready)
        require({"oauth_usage", "oauth_profile"}.issubset(self.seen), "oauth_account_calls")
        require(history() == answers and [s for s in self.seen if s in self.steps] == list(self.steps),
                "oauth_restart_history")
        reasons = sql(f"""SELECT payload_json::jsonb #>> '{{item,encrypted_content}}',
                 payload_json::jsonb #>> '{{item,content,0,text}}' FROM agent_commits
                 WHERE agent_id={agent} AND type='reasoning' ORDER BY commit_index,ordinal""").decode().splitlines()
        require(reasons == ["private_oauth_seed|", "|private_oauth_to_deepseek", "private_deepseek_to_oauth|"],
                "private_reasoning_storage")
        report["completed"].extend(["private_state_isolation", "oauth_restart_history"])


if __name__ == "__main__":
    acp_peer()
