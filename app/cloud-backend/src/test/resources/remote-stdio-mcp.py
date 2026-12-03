"""Minimal MCP subprocess: run in B's configured working directory."""

import base64
import json
import sys
from pathlib import Path

pending = {}
for line in sys.stdin:
    request = json.loads(line)
    request_id = request.get("id")
    method = request["method"]
    params = request.get("params", {})
    if method == "initialize":
        result = {
            "protocolVersion": params["protocolVersion"],
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "stdio-fixture", "version": "1"},
        }
    elif method == "tools/list":
        schema = {"type": "object", "properties": {"label": {"type": "string"}}}
        result = {"tools": [{"name": name, "inputSchema": schema} for name in ("probe", "wait")]}
    elif method == "tools/call":
        label = params["arguments"]["label"]
        if params["name"] == "wait":
            pending[request_id] = label
            with Path("started.jsonl").open("a") as marker:
                marker.write(json.dumps({"label": label, "id": request_id}) + "\n")
            continue
        result = {"content": [
            {"type": "text", "text": f"{Path('host.txt').read_text()}:{label}"},
            {
                "type": "image",
                "mimeType": "image/png",
                "data": base64.b64encode(Path("pixel.png").read_bytes()).decode(),
            },
        ]}
    elif method == "notifications/cancelled":
        cancelled_id = params["requestId"]
        if cancelled_id in pending:
            marker = Path("cancelled.tmp")
            marker.write_text(json.dumps({"id": cancelled_id}))
            marker.replace("cancelled.json")
            pending.pop(cancelled_id)
        continue
    elif request_id is None:
        continue
    else:
        print(json.dumps({"jsonrpc": "2.0", "id": request_id,
                          "error": {"code": -32601, "message": "Unsupported method"}}), flush=True)
        continue
    print(json.dumps({"jsonrpc": "2.0", "id": request_id, "result": result}), flush=True)
