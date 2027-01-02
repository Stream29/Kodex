"""U1 & U4 minimal loopback API-Key HTTP/SSE Responses protocol stub.

Closes P1-04 (stub thread join liveness check) & P1-13 (strict queue + arrival-time sequence):
- Lazy-imports `aiohttp` only when starting the live loopback server.
- Listens on `127.0.0.1:0` (ephemeral port Q), routes `/<slot>/models` and `/<slot>/responses`.
- `strict_queue=True` fails explicitly (HTTP 500 + `unexpected=True`) if an unplanned request
  arrives on an empty slot queue — NEVER masks unexpected retries with a silent normal `"ack"`.
- Assigns monotonic `arrival_seq` AT REQUEST ARRIVAL before blocking on barriers so cross-binding
  handoff captures EVERY post-switch request without off-by-one skipping.
- `stop()` verifies the background server thread actually terminated, raising if still alive.
"""

from __future__ import annotations

import asyncio
import json
import threading
import time
from collections import deque
from dataclasses import dataclass
from typing import Any, Mapping, Sequence

DEFAULT_REASONING_LEVELS: tuple[dict[str, str], ...] = (
    {"effort": "low", "description": "low"},
    {"effort": "medium", "description": "medium"},
    {"effort": "high", "description": "high"},
)


@dataclass(frozen=True)
class StubModelSpec:
    model_id: str
    context_window: int = 32768
    max_output_tokens: int = 4096
    effective_context_window_percent: int = 95
    default_reasoning_level: str = "medium"
    supported_reasoning_levels: tuple[dict[str, str], ...] = DEFAULT_REASONING_LEVELS


@dataclass
class StubTurnPlan:
    """One scripted response plan consumed by a single incoming POST /<slot>/responses."""

    kind: str = "normal"  # "normal" | "barrier" | "eof_before_visible" | "eof_after_visible" | "http_error" | "unexpected_request"
    text_chunks: tuple[str, ...] = ("smoke-ok",)
    http_status: int = 500
    error_message: str = "stub injected error"
    barrier_id: str | None = None
    barrier_timeout_seconds: float = 30.0
    extra_output_tokens: int = 0
    phase_tag: str = ""

    def validate(self) -> None:
        allowed = ("normal", "barrier", "eof_before_visible", "eof_after_visible", "http_error")
        if self.kind not in allowed:
            raise ValueError(f"Unsupported StubTurnPlan.kind: {self.kind!r}")
        if self.kind == "barrier" and not self.barrier_id:
            raise ValueError("Barrier plan requires non-empty barrier_id.")
        if self.kind == "eof_after_visible" and not any(c for c in self.text_chunks):
            raise ValueError("eof_after_visible requires at least one non-empty visible delta chunk.")


@dataclass(frozen=True)
class RecordedProtocolRequest:
    """Minimal non-secret protocol metadata recorded for assertions (never stores API keys)."""

    slot: str
    arrival_seq: int
    seq: int
    model: str
    reasoning_effort: str | None
    input_item_count: int
    estimated_input_tokens: int
    marker_hits: tuple[str, ...]
    plan_kind: str
    sent_visible_delta: bool
    terminated_cleanly: bool
    unexpected: bool = False
    barrier_timed_out: bool = False
    in_flight: bool = False
    phase_tag: str = ""


def build_models_payload(models: Sequence[StubModelSpec]) -> dict[str, Any]:
    """Build strict OpenAI `/models` response avoiding `models.dev` enrichment."""
    if not models:
        raise ValueError("Stub slot must expose at least one explicit model.")
    data: list[dict[str, Any]] = []
    seen: set[str] = set()
    for m in models:
        if not m.model_id or m.model_id in seen:
            raise ValueError(f"Duplicate or empty model_id: {m.model_id!r}")
        seen.add(m.model_id)
        if m.context_window <= 0 or m.max_output_tokens <= 0:
            raise ValueError(f"Model {m.model_id!r} limits must be positive.")
        if not m.supported_reasoning_levels:
            raise ValueError(f"Model {m.model_id!r} must specify explicit supported_reasoning_levels.")
        data.append(
            {
                "id": m.model_id,
                "object": "model",
                "display_name": m.model_id,
                "context_window": m.context_window,
                "max_output_tokens": m.max_output_tokens,
                "effective_context_window_percent": m.effective_context_window_percent,
                "default_reasoning_level": m.default_reasoning_level,
                "supported_reasoning_levels": [dict(level) for level in m.supported_reasoning_levels],
                "supported_in_api": True,
                "input_modalities": ["text"],
            }
        )
    return {"object": "list", "data": data}


def build_sse_frame(event_type: str, payload: Mapping[str, Any]) -> bytes:
    encoded = json.dumps(payload, separators=(",", ":"), ensure_ascii=False)
    return f"event: {event_type}\ndata: {encoded}\n\n".encode("utf-8")


def estimate_prompt_tokens(request_body: Mapping[str, Any]) -> int:
    raw_input = request_body.get("input", "")
    instructions = request_body.get("instructions", "")
    serialized = json.dumps({"instructions": instructions, "input": raw_input}, ensure_ascii=False)
    return max(16, (len(serialized.encode("utf-8")) + 3) // 4)


def extract_text_markers(request_body: Mapping[str, Any], watched_markers: Sequence[str]) -> tuple[str, ...]:
    if not watched_markers:
        return ()
    if isinstance(watched_markers, (str, bytes)):
        raise TypeError("watched_markers_must_be_sequence_of_str")
    validated: list[str] = []
    for m in watched_markers:
        if not isinstance(m, str) or not m:
            raise TypeError("watched_marker_must_be_non_empty_str")
        validated.append(m)
    serialized = json.dumps(request_body.get("input", ""), ensure_ascii=False)
    instructions = str(request_body.get("instructions", ""))
    combined = f"{instructions}\n{serialized}"
    return tuple(m for m in validated if m in combined)


def build_response_sse_sequence(
    *,
    response_id: str,
    model: str,
    text_chunks: Sequence[str],
    input_tokens: int,
    extra_output_tokens: int = 0,
    include_terminal: bool = True,
) -> list[tuple[str, dict[str, Any]]]:
    full_text = "".join(text_chunks)
    output_tokens = max(4, (len(full_text.encode("utf-8")) + 3) // 4) + max(0, extra_output_tokens)
    item_id = f"msg_{response_id}"
    events: list[tuple[str, dict[str, Any]]] = [
        (
            "response.created",
            {
                "type": "response.created",
                "response": {
                    "id": response_id,
                    "object": "response",
                    "status": "in_progress",
                    "model": model,
                    "output": [],
                },
            },
        ),
        (
            "response.output_item.added",
            {
                "type": "response.output_item.added",
                "output_index": 0,
                "item": {
                    "id": item_id,
                    "type": "message",
                    "role": "assistant",
                    "status": "in_progress",
                    "content": [],
                },
            },
        ),
        (
            "response.content_part.added",
            {
                "type": "response.content_part.added",
                "item_id": item_id,
                "output_index": 0,
                "content_index": 0,
                "part": {"type": "output_text", "text": ""},
            },
        ),
    ]
    for chunk in text_chunks:
        events.append(
            (
                "response.output_text.delta",
                {
                    "type": "response.output_text.delta",
                    "item_id": item_id,
                    "output_index": 0,
                    "content_index": 0,
                    "delta": chunk,
                },
            )
        )
    if include_terminal:
        events.extend(
            [
                (
                    "response.output_text.done",
                    {
                        "type": "response.output_text.done",
                        "item_id": item_id,
                        "output_index": 0,
                        "content_index": 0,
                        "text": full_text,
                    },
                ),
                (
                    "response.content_part.done",
                    {
                        "type": "response.content_part.done",
                        "item_id": item_id,
                        "output_index": 0,
                        "content_index": 0,
                        "part": {"type": "output_text", "text": full_text},
                    },
                ),
                (
                    "response.output_item.done",
                    {
                        "type": "response.output_item.done",
                        "output_index": 0,
                        "item": {
                            "id": item_id,
                            "type": "message",
                            "role": "assistant",
                            "status": "completed",
                            "content": [{"type": "output_text", "text": full_text}],
                        },
                    },
                ),
                (
                    "response.completed",
                    {
                        "type": "response.completed",
                        "response": {
                            "id": response_id,
                            "object": "response",
                            "status": "completed",
                            "model": model,
                            "output": [
                                {
                                    "id": item_id,
                                    "type": "message",
                                    "role": "assistant",
                                    "status": "completed",
                                    "content": [{"type": "output_text", "text": full_text}],
                                }
                            ],
                            "usage": {
                                "input_tokens": input_tokens,
                                "output_tokens": output_tokens,
                                "total_tokens": input_tokens + output_tokens,
                            },
                        },
                    },
                ),
            ]
        )
    return events


class SlotScriptState:
    """Thread-safe pure state holder for stub slots, strict queues, arrival seqs, and barriers (P1-13)."""

    def __init__(self, slots: Mapping[str, Sequence[StubModelSpec]], *, strict_queue: bool = True) -> None:
        if not slots:
            raise ValueError("Stub requires at least one named slot.")
        self._lock = threading.Lock()
        self.strict_queue = strict_queue
        self._models: dict[str, tuple[StubModelSpec, ...]] = {
            slot: tuple(models) for slot, models in slots.items()
        }
        self._queues: dict[str, deque[StubTurnPlan]] = {slot: deque() for slot in slots}
        self._records: list[RecordedProtocolRequest] = []
        self._watched_markers: list[str] = []
        self._arrival_seq = 0
        self._seq = 0
        self._barrier_entered: dict[str, threading.Event] = {}
        self._barrier_release: dict[str, threading.Event] = {}

    def slot_names(self) -> tuple[str, ...]:
        return tuple(self._models.keys())

    def models_for_slot(self, slot: str) -> tuple[StubModelSpec, ...]:
        if slot not in self._models:
            raise KeyError(f"Unknown stub slot: {slot!r}")
        return self._models[slot]

    def current_arrival_seq(self) -> int:
        """Return latest arrival sequence assigned so callers can fence post-switch arrivals cleanly."""
        with self._lock:
            return self._arrival_seq

    def watch_markers(self, *markers: str) -> None:
        if not markers:
            raise TypeError("watch_markers_requires_at_least_one_non_empty_str")
        validated: list[str] = []
        for m in markers:
            if not isinstance(m, str) or not m.strip():
                raise TypeError("watched_marker_must_be_non_empty_str")
            validated.append(m)
        with self._lock:
            for m in validated:
                if m not in self._watched_markers:
                    self._watched_markers.append(m)

    def enqueue(self, slot: str, plan: StubTurnPlan) -> None:
        plan.validate()
        with self._lock:
            if slot not in self._queues:
                raise KeyError(f"Unknown stub slot: {slot!r}")
            if plan.kind == "barrier" and plan.barrier_id:
                self._barrier_entered[plan.barrier_id] = threading.Event()
                self._barrier_release[plan.barrier_id] = threading.Event()
            self._queues[slot].append(plan)

    def begin_request(self, slot: str, request_body: Mapping[str, Any] | None = None) -> tuple[int, StubTurnPlan]:
        """Atomically assign `arrival_seq`, pop plan, and record arrival immediately (closes P1-13)."""
        with self._lock:
            if slot not in self._queues:
                raise KeyError(f"Unknown stub slot: {slot!r}")
            self._arrival_seq += 1
            arr_seq = self._arrival_seq
            if self._queues[slot]:
                plan = self._queues[slot].popleft()
            elif self.strict_queue:
                plan = StubTurnPlan(
                    kind="unexpected_request",
                    http_status=500,
                    error_message=f"unexpected_unplanned_request_on_{slot}",
                )
            else:
                plan = StubTurnPlan(kind="normal", text_chunks=(f"ack-{slot}",))
            watched = tuple(self._watched_markers)
            body = request_body or {}
            raw_input = body.get("input")
            input_count = len(raw_input) if isinstance(raw_input, list) else (1 if raw_input else 0)
            reasoning = body.get("reasoning")
            effort = reasoning.get("effort") if isinstance(reasoning, Mapping) else None
            arrival_rec = RecordedProtocolRequest(
                slot=slot,
                arrival_seq=arr_seq,
                seq=arr_seq,
                model=str(body.get("model", "")),
                reasoning_effort=str(effort) if effort is not None else None,
                input_item_count=input_count,
                estimated_input_tokens=estimate_prompt_tokens(body) if body else 0,
                marker_hits=extract_text_markers(body, watched) if body else (),
                plan_kind=plan.kind,
                sent_visible_delta=False,
                terminated_cleanly=False,
                unexpected=(plan.kind == "unexpected_request"),
                barrier_timed_out=False,
                in_flight=(plan.kind not in ("http_error", "unexpected_request")),
                phase_tag=plan.phase_tag,
            )
            self._records.append(arrival_rec)
            return arr_seq, plan

    def mark_barrier_entered(self, barrier_id: str) -> threading.Event:
        with self._lock:
            entered = self._barrier_entered.setdefault(barrier_id, threading.Event())
            release = self._barrier_release.setdefault(barrier_id, threading.Event())
        entered.set()
        return release

    def wait_barrier_entered(self, barrier_id: str, timeout_seconds: float) -> bool:
        with self._lock:
            ev = self._barrier_entered.setdefault(barrier_id, threading.Event())
        return ev.wait(timeout=timeout_seconds)

    def release_barrier(self, barrier_id: str) -> None:
        with self._lock:
            ev = self._barrier_release.setdefault(barrier_id, threading.Event())
        ev.set()

    def record_request(
        self,
        *,
        slot: str,
        arrival_seq: int,
        request_body: Mapping[str, Any],
        plan: StubTurnPlan,
        sent_visible_delta: bool,
        terminated_cleanly: bool,
        barrier_timed_out: bool = False,
    ) -> RecordedProtocolRequest:
        with self._lock:
            self._seq += 1
            seq = self._seq
            watched = tuple(self._watched_markers)
        raw_input = request_body.get("input")
        input_count = len(raw_input) if isinstance(raw_input, list) else (1 if raw_input else 0)
        reasoning = request_body.get("reasoning")
        effort = reasoning.get("effort") if isinstance(reasoning, Mapping) else None
        model = str(request_body.get("model", ""))
        rec = RecordedProtocolRequest(
            slot=slot,
            arrival_seq=arrival_seq,
            seq=seq,
            model=model,
            reasoning_effort=str(effort) if effort is not None else None,
            input_item_count=input_count,
            estimated_input_tokens=estimate_prompt_tokens(request_body),
            marker_hits=extract_text_markers(request_body, watched),
            plan_kind=plan.kind,
            sent_visible_delta=sent_visible_delta,
            terminated_cleanly=terminated_cleanly,
            unexpected=(plan.kind == "unexpected_request"),
            barrier_timed_out=barrier_timed_out,
            in_flight=False,
            phase_tag=plan.phase_tag,
        )
        with self._lock:
            for idx, existing in enumerate(self._records):
                if existing.arrival_seq == arrival_seq:
                    self._records[idx] = rec
                    return rec
            self._records.append(rec)
        return rec

    def detect_anomalies(self) -> list[str]:
        """Report ANY unexpected arrival or barrier timeout across all slots (closes P1-13)."""
        anomalies: list[str] = []
        with self._lock:
            for r in self._records:
                if r.unexpected:
                    anomalies.append(f"unexpected_request:{r.slot}")
                if r.barrier_timed_out:
                    anomalies.append(f"barrier_timed_out:{r.slot}")
        return anomalies

    def records(self, slot: str | None = None, *, arrived_after_seq: int = 0) -> list[RecordedProtocolRequest]:
        with self._lock:
            out = [r for r in self._records if r.arrival_seq > arrived_after_seq]
            if slot is not None:
                out = [r for r in out if r.slot == slot]
            return out


class LoopbackResponsesStub:
    """Live `aiohttp` loopback server hosting `/<slot>/models` and `/<slot>/responses` on 127.0.0.1:0."""

    def __init__(self, state: SlotScriptState, *, expected_api_key: str) -> None:
        if not expected_api_key:
            raise ValueError("Stub expected_api_key must be non-empty.")
        self.state = state
        self._expected_api_key = expected_api_key
        self._port: int | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._ready = threading.Event()
        self._stop_event: asyncio.Event | None = None
        self._startup_error: BaseException | None = None

    @property
    def port(self) -> int:
        if self._port is None:
            raise RuntimeError("stub_not_started")
        return self._port

    def base_url(self, slot: str) -> str:
        self.state.models_for_slot(slot)
        return f"http://127.0.0.1:{self.port}/{slot}"

    def is_alive(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def start(self, timeout_seconds: float = 10.0) -> int:
        try:
            import aiohttp.web as web
        except ImportError as exc:
            raise RuntimeError("aiohttp_missing_for_stub") from exc

        def _runner() -> None:
            loop = asyncio.new_event_loop()
            asyncio.set_event_loop(loop)
            self._loop = loop
            self._stop_event = asyncio.Event()
            try:
                loop.run_until_complete(self._serve(web))
            except BaseException as exc:
                self._startup_error = exc
                self._ready.set()
            finally:
                loop.close()

        self._thread = threading.Thread(target=_runner, name="kodex-smoke-stub", daemon=True)
        self._thread.start()
        if not self._ready.wait(timeout=timeout_seconds):
            raise TimeoutError("stub_start_timeout")
        if self._startup_error is not None:
            raise RuntimeError("stub_start_failed") from self._startup_error
        return self.port

    def stop(self, timeout_seconds: float = 5.0) -> None:
        """Stop stub server and fail closed if the background thread does not exit (closes P1-04)."""
        if self._loop is not None and self._stop_event is not None:
            try:
                self._loop.call_soon_threadsafe(self._stop_event.set)
            except RuntimeError:
                pass
        if self._thread is not None:
            self._thread.join(timeout=max(0.5, timeout_seconds))
            if self._thread.is_alive():
                raise RuntimeError("stub_thread_still_alive")
            self._thread = None

    def _authorized(self, auth_header: str | None) -> bool:
        return auth_header == f"Bearer {self._expected_api_key}"

    async def _serve(self, web: Any) -> None:
        app = web.Application()
        app.router.add_get("/{slot}/models", self._handle_models)
        app.router.add_get("/{slot}/v1/models", self._handle_models)
        app.router.add_post("/{slot}/responses", self._handle_responses)
        app.router.add_post("/{slot}/v1/responses", self._handle_responses)

        runner = web.AppRunner(app, access_log=None)
        await runner.setup()
        site = web.TCPSite(runner, host="127.0.0.1", port=0)
        await site.start()
        sockets = getattr(site, "_server").sockets
        self._port = int(sockets[0].getsockname()[1])
        self._ready.set()
        try:
            assert self._stop_event is not None
            await self._stop_event.wait()
        finally:
            await runner.cleanup()

    async def _handle_models(self, request: Any) -> Any:
        import aiohttp.web as web

        if not self._authorized(request.headers.get("Authorization")):
            return web.json_response({"error": {"message": "unauthorized"}}, status=401)
        slot = request.match_info["slot"]
        try:
            models = self.state.models_for_slot(slot)
        except KeyError:
            return web.json_response({"error": {"message": "unknown slot"}}, status=404)
        return web.json_response(build_models_payload(models))

    async def _handle_responses(self, request: Any) -> Any:
        import aiohttp.web as web

        if not self._authorized(request.headers.get("Authorization")):
            return web.json_response({"error": {"message": "unauthorized"}}, status=401)
        slot = request.match_info["slot"]
        try:
            self.state.models_for_slot(slot)
        except KeyError:
            return web.json_response({"error": {"message": "unknown slot"}}, status=404)

        try:
            body = await request.json()
        except Exception:
            return web.json_response({"error": {"message": "invalid json"}}, status=400)
        if not isinstance(body, Mapping):
            return web.json_response({"error": {"message": "json object required"}}, status=400)

        arrival_seq, plan = self.state.begin_request(slot, request_body=body)
        if plan.kind in ("http_error", "unexpected_request"):
            self.state.record_request(
                slot=slot,
                arrival_seq=arrival_seq,
                request_body=body,
                plan=plan,
                sent_visible_delta=False,
                terminated_cleanly=False,
            )
            return web.json_response({"error": {"message": plan.error_message}}, status=plan.http_status)

        resp = web.StreamResponse(
            status=200,
            headers={
                "Content-Type": "text/event-stream; charset=utf-8",
                "Cache-Control": "no-cache",
                "Connection": "close",
            },
        )
        await resp.prepare(request)

        model = str(body.get("model") or self.state.models_for_slot(slot)[0].model_id)
        response_id = f"resp_{slot}_{arrival_seq}"
        input_tokens = estimate_prompt_tokens(body)
        sent_visible = False
        clean_done = False
        barrier_timed_out = False

        try:
            if plan.kind == "eof_before_visible":
                ev_type, ev_payload = build_response_sse_sequence(
                    response_id=response_id,
                    model=model,
                    text_chunks=(),
                    input_tokens=input_tokens,
                    include_terminal=False,
                )[0]
                await resp.write(build_sse_frame(ev_type, ev_payload))
                resp.force_close()
                if request.transport is not None:
                    request.transport.close()
                return resp

            if plan.kind == "eof_after_visible":
                events = build_response_sse_sequence(
                    response_id=response_id,
                    model=model,
                    text_chunks=plan.text_chunks,
                    input_tokens=input_tokens,
                    include_terminal=False,
                )
                for ev_type, ev_payload in events:
                    await resp.write(build_sse_frame(ev_type, ev_payload))
                    if ev_type == "response.output_text.delta":
                        sent_visible = True
                resp.force_close()
                if request.transport is not None:
                    request.transport.close()
                return resp

            if plan.kind == "barrier":
                events = build_response_sse_sequence(
                    response_id=response_id,
                    model=model,
                    text_chunks=plan.text_chunks,
                    input_tokens=input_tokens,
                    extra_output_tokens=plan.extra_output_tokens,
                    include_terminal=True,
                )
                for idx, (ev_type, ev_payload) in enumerate(events):
                    await resp.write(build_sse_frame(ev_type, ev_payload))
                    if ev_type == "response.output_text.delta":
                        sent_visible = True
                    if idx == 3 and plan.barrier_id:
                        release_ev = self.state.mark_barrier_entered(plan.barrier_id)
                        loop = asyncio.get_running_loop()
                        released = await loop.run_in_executor(None, release_ev.wait, plan.barrier_timeout_seconds)
                        if not released:
                            # P1-13: Barrier wait timed out -> fail closed! NEVER emit terminal `response.completed`!
                            barrier_timed_out = True
                            resp.force_close()
                            if request.transport is not None:
                                request.transport.close()
                            return resp
                await resp.write_eof()
                clean_done = True
                return resp

            events = build_response_sse_sequence(
                response_id=response_id,
                model=model,
                text_chunks=plan.text_chunks,
                input_tokens=input_tokens,
                extra_output_tokens=plan.extra_output_tokens,
                include_terminal=True,
            )
            for ev_type, ev_payload in events:
                await resp.write(build_sse_frame(ev_type, ev_payload))
                if ev_type == "response.output_text.delta":
                    sent_visible = True
            await resp.write_eof()
            clean_done = True
            return resp
        finally:
            self.state.record_request(
                slot=slot,
                arrival_seq=arrival_seq,
                request_body=body,
                plan=plan,
                sent_visible_delta=sent_visible,
                terminated_cleanly=clean_done,
                barrier_timed_out=barrier_timed_out,
            )
