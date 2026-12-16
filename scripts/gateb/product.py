"""Official Gate B: isolated product bodies only; never execute arbitrary model-selected tools."""
import base64
import json
from pathlib import Path
import subprocess as sp
import zlib

import synthetic
from thinkpad import FLASH, PRO, MAX_REPLY, message, require


def ceiling(model, inp, out):
    # RMB per million, all input at peak cache-miss rate. Round each call up to a fen.
    incoming, outgoing = {FLASH: (2, 8), PRO: (9, 27)}[model]
    return (incoming * inp + outgoing * out + 9999) // 10000


class Journey(synthetic.Journey):
    timeout = 180
    title = ""

    def __init__(self, work, relay, report, resume_at):
        super().__init__(work)
        self.relay, self.report = relay, report
        stages = ("media", "pro", "flash", "manual", "automatic", "retry")
        self.local = set(stages[:stages.index(resume_at)])
        if "media" in self.local:
            self.local.update(("title", "tool_result"))
            self.call_id = "gateb_media"
            self.prompt = synthetic.READ
            self.title = synthetic.TITLE
        else:
            self.prompt = (f"Call read_media exactly once with path {work}/gateb.png and detail original. "
                           "Do not call any other tool. After the image arrives reply only GATEB_MEDIA.")
        report["fixture_steps"] = sorted(self.local | {"growth", "overflow"})

    def reserve(self, step, req):
        model = req["model"]
        rows = self.report["requests"]
        require(not any(r.get("step") == step for r in rows), "duplicate_step")
        cost = ceiling(model, 1048576, 393216)
        require(self.report["reserved_fen"] + cost <= self.relay.budget, "budget")
        self.report["reserved_fen"] += cost
        self.relay.record(self.relay.budget - self.report["reserved_fen"], "hold:")
        row = dict(stage=self.relay.stage, step=step, model=model, route="shared",
                   effort=req.get("reasoning", {}).get("effort"), reserved_fen=cost)
        rows.append(row)
        return row

    def send(self, path, body, row):
        # Only the reviewed helper opens HTTPS. Never interpolate credentials, URLs or arbitrary
        # request text into shell syntax. Terminal stdout is captured, not echoed to the operator.
        src = Path(__file__).with_name("thinkpad.py").read_text().split('if __name__ == "__main__":')[0]
        packed = base64.b64encode(zlib.compress(body)).decode()
        require(path in ("/models", "/responses", "/alpha/search") and len(packed) < 100000, "transport")
        command = ("uv run --offline --no-project --no-python-downloads python -I -B - <<'PY'\n" +
                   src + f"\ntry:\n    product({path!r}, {packed!r})\nexcept BaseException:\n    sys.exit(1)\nPY\n")
        row["state"] = "outcome_unknown"
        result = sp.run(["kodex", "terminal", "spawn", "--env", "thinkpad-ubuntu", "--no-tty",
                         "--no-notify", "--timeout", "65", "--ttl", "75", "--max-output-tokens", "64000",
                         "--stdin"], input=command.encode(), capture_output=True, timeout=80, check=True)
        receipt = json.loads(result.stdout)
        row["ref"] = receipt["ref"]
        require(receipt["environmentName"] == "thinkpad-ubuntu" and
                receipt["lifecycle"] == {"type": "exited", "exitCode": 0}, "thinkpad_exit")
        raw = receipt["output"]
        if receipt["truncated"] or len(raw) != receipt["totalByteCount"]:
            # Retrieve the same terminal. Never spawn a replacement to recover a missing reply.
            chunks = sp.check_output(["kodex", "terminal", "read", "--follow", "--", receipt["ref"]],
                                     stderr=sp.DEVNULL, timeout=15)
            raw = "".join(json.loads(line)["text"] for line in chunks.splitlines())
        require(len(raw) == receipt["totalByteCount"], "incomplete_return")
        status, kind, encoded = json.loads(raw)
        data = zlib.decompress(base64.b64decode(encoded, validate=True))
        row.update(http=status, state="reply_received")
        require(status == 200 and 0 < len(data) <= MAX_REPLY, "official_status")
        require(kind == ("text/event-stream" if path == "/responses" else "application/json"), "mime")
        return status, kind, data

    def answer(self, data, row):
        events = [json.loads(line[5:]) for line in data.decode().split("\n")
                  if line.startswith("data:") and line[5:].strip() != "[DONE]"]
        require(events and events[-1]["type"] == "response.completed" and
                sum(e["type"] == "response.completed" for e in events) == 1, "terminal")
        complete = events[-1]["response"]
        require(complete["status"] == "completed" and not complete.get("error"), "incomplete")
        usage = complete["usage"]
        inp, out, total = (usage[k] for k in ("input_tokens", "output_tokens", "total_tokens"))
        require(all(type(n) is int for n in (inp, out, total)) and 0 < inp <= 1048576 and
                0 < out <= 393216 and inp + out == total, "usage")
        cost = ceiling(row["model"], inp, out)
        row.update(input_tokens=inp, output_tokens=out, total_tokens=total, ceiling_fen=cost)
        self.report["reserved_fen"] -= row["reserved_fen"] - cost
        self.relay.record(self.relay.budget - self.report["reserved_fen"], "settle:")
        output = complete["output"]
        row["events"] = list(dict.fromkeys(e["type"] for e in events))
        row["items"] = [i["type"] for i in output]
        media = row["step"] == "media"
        # Check both intermediate wire items and the final snapshot before passing any bytes
        # to the runner. No shell, patch, extra call or divergent argument stream may run.
        calls = []
        for index, item in enumerate(output):
            if item["type"] == "function_call":
                require(media and item["name"] == "read_media" and
                        json.loads(item["arguments"]) == {"path": str(self.work / "gateb.png"),
                                                         "detail": "original"}, "tool_scope")
                calls.append(index)
            else:
                require(item["type"] in ("message", "reasoning"), "output_type")
        require(len(calls) == int(media), "tool_count")
        fragments = []
        for event in events[:-1]:
            kind = event["type"]
            if "response" in event:
                require(not event["response"].get("output"), "pending_output")
            if "item" in event:
                item = event["item"]
                final = output[event["output_index"]]
                require(item["type"] == final["type"], "item_type")
                if item["type"] == "function_call":
                    require(item.get("name") == final["name"] and item.get("call_id") == final["call_id"]
                            and item.get("arguments") in (None, "", final["arguments"]), "tool_item")
            if "call" in kind:
                require(kind in ("response.function_call_arguments.delta", "response.function_call_arguments.done")
                        and event["output_index"] in calls, "tool_event")
                if kind.endswith(".delta"):
                    fragments.append(event["delta"])
                else:
                    require(event["arguments"] == output[calls[0]]["arguments"], "tool_done")
        row["checked"] = True
        if media:
            item = output[calls[0]]
            require(not fragments or "".join(fragments) == item["arguments"], "tool_delta")
            self.call_id = item["call_id"]
            return None
        text = [p["text"] for i in output if i["type"] == "message" for p in i["content"]
                if p["type"] == "output_text"]
        require(text and text[-1].strip(), "empty_text")
        return text[-1].strip()

    def submission(self, step):
        return f"Without using tools, reply only GATEB_{step.upper()}."

    def reply(self, req, body):
        items = req["input"]
        title = req.get("text", {}).get("format", {}).get("name") == "session_title"
        step = "title" if title else self.next
        require(req["stream"] is True and not req.get("store") and "previous_response_id" not in req
                and "conversation" not in req and req["model"] == (PRO if step == "pro" else FLASH), "projection")
        if step in self.local:
            if step == "automatic":
                self.summary = synthetic.SUMMARY + " automatic"
            return super().reply(req)
        if title:
            require(not req.get("tools") and items == [message(f"User prompt:\n{self.prompt}\n")], "title")
        elif step in ("manual", "automatic"):
            require(not req.get("tools") and "compacting an ongoing engineering session" in req["instructions"]
                    and items[-1]["content"][0]["text"].startswith("Summarize the conversation above"), "compact")
        else:
            require({t["name"] for t in req["tools"]} == {"apply_patch", "read_media", "spawn_terminal"}, "tools")
            if step == "media":
                require(message(self.prompt) in items, "prompt")
            elif step in ("tool_result", "pro", "flash"):
                synthetic.verify_image(items, self.call_id)
            elif step == "growth":
                # Populate compressible history without paying for a generated long answer.
                self.next = "idle"
                self.seen.append(step)
                return synthetic.result(FLASH, synthetic.LONG)
            elif step == "overflow":
                require(synthetic.LONG in json.dumps(items), "growth")
                self.before = len(body)
                self.next = "automatic"
                self.seen.append(step)
                return synthetic.reject(True)
            elif step == "retry":
                require(self.summary in json.dumps(items, ensure_ascii=False) or
                        any(self.summary in p.get("text", "") for i in items if i["type"] == "message"
                            for p in i["content"]), "summary_projection")
                require(len(body) < self.before, "window_not_reduced")
            else:
                require(False, "unexpected_step")
        row = self.reserve(step, req)
        reply = self.send("/responses", body, row)
        answer = self.answer(reply[2], row)
        if title:
            self.title = json.loads(answer)["title"].strip()
        else:
            if step == "automatic":
                self.summary = answer
            self.next = {"media": "tool_result", "automatic": "retry"}.get(step, "idle")
        self.seen.append(step)
        return reply

    def finish(self, cmd, sql, agent, target, done, restart, submit, report, provider, until, gateway):
        rows = cmd("agent", "sql", "--stdin", data=(
            f"SELECT payload_json FROM agent_commits WHERE agent_id={agent} AND type='tool_read_media'"
        ).encode())
        require(not rows["truncated"] and len(rows["rows"]) == 1, "sql_tool_count")
        payload = json.loads(rows["rows"][0][0])
        require(payload["call_id"] == self.call_id and payload["result"]["output"] == {
            "image_url": "data:image/png;base64," + synthetic.PNG, "detail": "original"}, "media_history")
        done.extend(["history_sql", "single_media_execution"])
