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


def title_normalizer(java, classpath):
    # Use the same Kotlin normalizer as the backend; never evaluate model text as code.
    def normalize(value):
        encoded = base64.b64encode(value.encode()).decode()
        source = (
            "import java.util.Base64;\n"
            "import java.nio.charset.StandardCharsets;\n"
            "import io.github.stream29.kodex.cli.sessiontitle.OpenAiSessionTitleGeneratorKt;\n"
            f'var raw = new String(Base64.getDecoder().decode("{encoded}"), StandardCharsets.UTF_8);\n'
            "var title = OpenAiSessionTitleGeneratorKt.sanitizeGeneratedSessionTitle(raw);\n"
            "System.out.println(Base64.getEncoder().encodeToString(title.getBytes(StandardCharsets.UTF_8)));\n"
            "/exit\n")
        cp = ":".join(p for p in classpath.split(":") if Path(p).exists())
        result = sp.run([java.with_name("jshell"), "-s", "--class-path", cp, "-"],
                        input=source.encode(), capture_output=True, timeout=20, check=True)
        normalized = base64.b64decode(result.stdout.strip(), validate=True).decode()
        require(normalized, "invalid_title")
        return normalized
    return normalize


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
            if step in ("media", "text"):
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
        reply, answer = self.exchange(step, req, body)
        if title:
            self.title = self.normalize_title(json.loads(answer)["title"])
        else:
            if step == "automatic":
                self.summary = answer
            self.next = {"media": "tool_result", "automatic": "retry"}.get(step, "idle")
        self.seen.append(step)
        return reply

    def exchange(self, step, req, body):
        row = self.reserve(step, req)
        reply = self.send("/responses", body, row)
        return reply, self.answer(reply[2], row)

    def finish(self, cmd, sql, agent, target, done, restart, submit, report, provider, until, gateway):
        rows = cmd("agent", "sql", "--stdin", data=(
            f"SELECT payload_json FROM agent_commits WHERE agent_id={agent} AND type='tool_read_media'"
        ).encode())
        require(not rows["truncated"] and len(rows["rows"]) == 1, "sql_tool_count")
        payload = json.loads(rows["rows"][0][0])
        require(payload["call_id"] == self.call_id and payload["result"]["output"] == {
            "image_url": "data:image/png;base64," + synthetic.PNG, "detail": "original"}, "media_history")
        done.extend(["history_sql", "single_media_execution"])


class TextJourney(Journey):
    """New, text-only tasks. No preceding media instructions or authorized tool call."""
    prompt = "Answer in plain text without tools. What word follows north in this pair: north, amber? Reply only AMBER."
    recovery = "This is a plain text exercise. Without tools, reply with exactly the word VIOLET."

    def __init__(self, work, relay, report, resume_at):
        synthetic.Journey.__init__(self, work)
        self.relay, self.report, self.next = relay, report, "text"
        self.local = set()
        self.answers = {}
        report["fixture_steps"] = ["catalog", "growth", "overflow", "automatic"]
        self.first_answer = "AMBER"
        if resume_at in ("manual", "retry"):
            self.prompt = ("Record this fictional reading list in plain text, with no tools. "
                           "First: Paper Rivers. Second: The Copper Moon. No pending work.")
            self.first_answer = "Reading list noted: Paper Rivers, then The Copper Moon."
            report["fixture_steps"].extend(["text", "title"])
        if resume_at == "retry":
            report["fixture_steps"].append("manual")
        report["mode"] = "text_evidence"
        report["loopback_requests"] = self.seen

    def reply(self, req, body=None):
        require(all(i["type"] not in ("function_call", "custom_tool_call", "function_call_output",
                                       "custom_tool_call_output") for i in req["input"]), "unexpected_history")
        return super().reply(req, body if body is not None else json.dumps(req).encode())

    def exchange(self, step, req, body):
        require(step in ("text", "title", "manual", "automatic", "retry"), "text_only")
        if step == "manual":
            require(message(self.prompt) in req["input"], "manual_history")
        if step == "automatic":
            require(message(self.recovery) in req["input"], "missing_recovery_task")
            answer = "The earlier exercise is finished. The only remaining user task is: " + self.recovery
            reply = synthetic.result(FLASH, answer)
        elif self.relay.synthetic or step in self.report["fixture_steps"]:
            answer = {"text": self.first_answer, "title": json.dumps({"title": 'Title: "Plain   text exercise!"'}),
                      "manual": "The word exercise is complete.", "retry": "VIOLET"}[step]
            reply = synthetic.result(FLASH, answer)
        else:
            reply, answer = super().exchange(step, req, body)
        self.answers[step] = answer
        return reply, answer

    def run(self, cmd, sql, provider, restart, until, report, gateway):
        done = report["completed"]
        settings = cmd("settings", "get")
        settings["sessionTitle"] = dict(providerId=provider, model=FLASH, reasoningEffort="low")
        cmd("settings", "set", "--stdin", data=json.dumps(settings).encode())
        require(cmd("settings", "get")["sessionTitle"]["providerId"] == provider, "title_settings")
        receipt = cmd("session", "spawn", "--provider", provider, "--model", FLASH, "--reasoning-effort", "low",
                      "--request-user-input-mode", "no_question", "--cwd", "gateb:" + str(self.work),
                      "--message", self.prompt)
        agent = int(receipt["root_agent_id"])
        require(agent > 1 and receipt["submitted"], "text_spawn")
        target = ("--agent", str(agent))

        def idle(step):
            state = cmd("agent", "status", *target)
            require(state["model"] == FLASH and state["provider_id"] == provider, "binding")
            require(not state["has_error"], "agent_error")
            return not state["running"] and step in self.seen

        def confirmed(label, check):
            report["stage"] = label
            until(check, self.timeout)
            done.append(label)

        def rows(kind):
            data = sql("SELECT coalesce(json_agg(payload_json::jsonb ORDER BY commit_index,ordinal),'[]') "
                       f"FROM agent_commits WHERE agent_id={agent} AND type='{kind}'")
            return json.loads(data)

        def finals():
            return ["".join(p["text"] for p in r["content"] if p["type"] == "output_text").strip()
                    for r in rows("assistant_message_final")]

        def summaries():
            return [r["summary"].strip() for r in rows("summary_compaction")]

        confirmed("text_idle", lambda: idle("text"))
        confirmed("text_sql", lambda: finals() == [self.answers["text"]] and self.answers["text"] == self.first_answer)
        confirmed("title_sql", lambda: "title" in self.seen and sql(
            f"SELECT name FROM session_catalog_view WHERE root_agent_id={agent}") == self.title.encode())
        self.next = report["stage"] = "manual"
        cmd("agent", "compact", *target)
        confirmed("manual_idle", lambda: idle("manual"))
        confirmed("manual_sql", lambda: summaries() == [self.answers["manual"]])
        self.next = "growth"
        cmd("agent", "submit", *target, "--message", "Prepare a disposable text-only exercise. No tools.")
        confirmed("growth_idle", lambda: idle("growth"))
        self.next = "overflow"
        cmd("agent", "submit", *target, "--message", self.recovery)
        confirmed("retry_idle", lambda: idle("retry"))
        confirmed("automatic_sql", lambda: summaries() == [self.answers["manual"], self.answers["automatic"]])
        confirmed("retry_sql", lambda: finals() == [self.first_answer, synthetic.LONG.strip(), "VIOLET"]
                  and self.answers["retry"] == "VIOLET")
        result = cmd("agent", "sql", "--stdin", data=(
            f"SELECT type FROM agent_commits WHERE agent_id={agent} AND (type='assistant_message_final' "
            "OR type='summary_compaction' OR type LIKE 'tool_%') ORDER BY commit_index,ordinal"
        ).encode())
        require(not result["truncated"] and [r[0] for r in result["rows"]] ==
                ["assistant_message_final", "summary_compaction", "assistant_message_final",
                 "summary_compaction", "assistant_message_final"], "sql_sequence")
        done.append("agent_sql_no_tools")
