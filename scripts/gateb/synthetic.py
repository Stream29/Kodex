"""Deterministic loopback responses for the isolated product. No transport to a real model."""
import base64
import json
import secrets

from offline import catalog, completed, response, sse, stream
from thinkpad import FLASH, PRO, SEARCH, message, require

TITLE = "Inspect synthetic media"
READ = "Read gateb.png and report its colour."
PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
SUMMARY = "Synthetic media inspected. Retain the result and continue."
LONG = "synthetic material " * 4000


def local(case, ticket):
    require(ticket.startswith("synthetic-"), "local_ticket")
    if case == "catalog":
        return 200, "application/json", json.dumps({"data": catalog()}).encode()
    if case == "session":
        return 200, "text/event-stream", stream()
    require(case in SEARCH, "unknown_search")
    return 200, "application/json", json.dumps({"output": json.dumps([case])}).encode()


def result(model, text=None, tool=None):
    reply = response()
    reply.update(model=model, id="resp_" + secrets.token_hex(8))
    thought, answer = reply["output"]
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


def verify_image(items):
    calls = [i for i in items if i.get("call_id") == "gateb_media"]
    require([i["type"] for i in calls] == ["function_call", "function_call_output"]
            and calls[0]["name"] == "read_media", "media_pair")
    images = [p for p in calls[1]["output"] if p["type"] == "input_image"]
    require(len(images) == 1 and images[0]["image_url"] == "data:image/png;base64," + PNG
            and images[0].get("detail") == "original", "media_payload")


class Journey:
    def __init__(self, work):
        self.work = work
        self.seen = []
        self.next = "media"

    def reply(self, req):
        model, items = req["model"], req["input"]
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

    def run(self, cmd, sql, provider, restart, until, report):
        (self.work / "gateb.png").write_bytes(base64.b64decode(PNG, validate=True))
        report["loopback_requests"] = self.seen
        done = report["completed"]
        settings = cmd("settings", "get")
        settings["sessionTitle"] = dict(providerId=provider, model=FLASH, reasoningEffort="low")
        cmd("settings", "set", "--stdin", data=json.dumps(settings).encode())
        require(cmd("settings", "get")["sessionTitle"]["providerId"] == provider, "title_settings")
        receipt = cmd("session", "spawn", "--provider", provider, "--model", FLASH, "--reasoning-effort", "low",
                      "--request-user-input-mode", "no_question", "--cwd", "gateb:" + str(self.work),
                      "--message", READ)
        agent = int(receipt["root_agent_id"])
        require(agent > 1 and receipt["submitted"], "media_spawn")
        target = ("--agent", str(agent))

        def ready(step, model=FLASH):
            state = cmd("agent", "status", *target)
            if state["running"] or step not in self.seen:
                return False
            require(state["model"] == model and state["provider_id"] == provider
                    and state["has_error"] == (step == "ordinary_400"), "turn_result")
            return True

        def submit(step, expected=None, model=FLASH):
            report["stage"] = self.next = step
            cmd("agent", "submit", *target, "--message", "Synthetic " + step)
            until(lambda: ready(expected or step, model))
            done.append(expected or step)

        until(lambda: ready("tool_result") and "title" in self.seen and sql(
            f"SELECT name FROM session_catalog_view WHERE root_agent_id={agent};") == TITLE.encode())
        done.extend(["title", "read_media", "tool_result"])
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
            f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} AND type='summary_compaction';") == b"1")
        done.append("manual")
        submit("growth")
        submit("overflow", "retry")
        require(sql(f"SELECT count(*) FROM agent_commits WHERE agent_id={agent} "
                    "AND type='summary_compaction';") == b"2", "automatic_checkpoint")
        done.append("automatic")
        submit("ordinary_400")
