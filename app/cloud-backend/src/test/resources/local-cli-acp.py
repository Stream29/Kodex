import json
import os
from pathlib import Path
import subprocess
import sys
import threading

root, cli = sys.argv[1:]
sid = os.environ["KODEX_ACP_SESSION_ID"]
external_session = "local-cli-fixture-" + sid

# Assert the environment itself, not just which credential eventually worked.
assert os.environ["KODEX_BACKEND_TOKEN"] == ""
assert not os.environ.get("KODEX_AGENT_TOKEN")
assert not os.environ.get("KODEX_AGENT_ID")


def record(path, value):
    temp = path.with_suffix(path.suffix + ".tmp")
    temp.write_text(json.dumps(value))
    temp.replace(path)


def collect(child, path):
    try:
        stdout, stderr = child.communicate(timeout=90)
    except subprocess.TimeoutExpired:
        child.kill()
        child.communicate()
        raise
    record(path, {"code": child.returncode, "stdout": stdout, "stderr": stderr})


for line in sys.stdin:
    rpc = json.loads(line)
    if "id" not in rpc:
        continue
    method = rpc["method"]
    result = {}
    if method == "initialize":
        result = {"protocolVersion": 1, "agentCapabilities": {"loadSession": True}}
    elif method in ("session/new", "session/resume", "session/load"):
        assert method == "session/new" or rpc["params"]["sessionId"] == external_session
        result = {"sessionId": external_session}
        record(Path(root, sid + ".bridge"), {"pid": os.getpid(), "method": method})
    elif method == "session/prompt":
        invocation = json.loads(rpc["params"]["prompt"][0]["text"])
        tag = invocation["tag"]
        child = subprocess.Popen([cli, *invocation["args"]], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        record(Path(root, tag + ".pid"), child.pid)
        threading.Thread(target=collect, args=(child, Path(root, tag + ".result")), daemon=True).start()
        result = {"stopReason": "end_turn"}
    print(json.dumps({"jsonrpc": "2.0", "id": rpc["id"], "result": result}), flush=True)
