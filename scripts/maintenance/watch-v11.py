"""One-shot macOS supervisor for the stopped-writer v9 -> v10 -> v11 window."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import plistlib
import signal
import subprocess
import sys
import time
import uuid


DOMAIN = f"gui/{os.getuid()}"
LAUNCHCTL = "/bin/launchctl"
EXPORTER = Path(__file__).resolve().with_name("export-v9-migration-manifest.py")


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as src:
        for block in iter(lambda: src.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def stop_worker(child):
    # A launchd job may lose permission to signal a group as it exits. Keep
    # the original phase/exit and require reconciliation if cleanup is unclear.
    try:
        os.killpg(child.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    except PermissionError:
        if child.poll() is None:
            Path("cleanup-unknown").touch()
            child.kill()


def submit(args):
    work = args.work.resolve()
    work.mkdir(mode=0o700)
    label = "io.kodex.upgrade." + uuid.uuid4().hex
    plist = work / "watch.plist"
    command = [sys.executable, str(Path(__file__).resolve()), "_run", label,
               str(args.site.resolve()), str(args.jar.resolve()), args.sha256,
               str(args.timeout), *args.writer]
    with plist.open("xb") as f:
        plistlib.dump({
            "Label": label, "ProgramArguments": command, "RunAtLoad": True,
            "KeepAlive": False, "WorkingDirectory": str(work), "Umask": 0o077,
            "EnvironmentVariables": {"JAVA_HOME": os.environ["JAVA_HOME"], "PATH": os.environ["PATH"]},
            "StandardOutPath": str(work / "private.log"), "StandardErrorPath": str(work / "private.log"),
        }, f)
    print(f"{DOMAIN}/{label} {work / 'status.json'}", flush=True)
    subprocess.run([LAUNCHCTL, "bootstrap", DOMAIN, str(plist)], check=True)


def supervise(label, site, jar, expected, timeout, *writers):
    work = Path.cwd()
    freeze = label.split(".")[-1]
    deadline = time.monotonic() + int(timeout)
    receipt = dict(unit=f"{DOMAIN}/{label}", freeze=freeze, target_sha256=expected, writers=writers,
                   deadline=int(time.time()) + int(timeout), pid=os.getpid())
    os.environ.update(KODEX_MIGRATION_CLASSPATH=jar, FREEZE_ID=freeze, KODEX_SITE=site,
                      TARGET_SHA256=expected, WRITER_LABEL=writers[0])
    driver = [sys.executable, str(EXPORTER.with_name("site-v11.py"))]

    def report(phase, code=None):
        receipt.update(phase=phase, exit=code, updated=int(time.time()))
        tmp = work / "status.tmp"
        tmp.write_text(json.dumps(receipt) + "\n")
        tmp.replace(work / "status.json")
        with (work / "history.jsonl").open("a") as out:
            print(json.dumps(receipt), file=out)

    def run(*cmd, expected_code=0):
        left = deadline - time.monotonic()
        if left <= 0:
            raise subprocess.TimeoutExpired(cmd, int(timeout))
        with subprocess.Popen(cmd, start_new_session=True, stdin=subprocess.DEVNULL,
                              stdout=subprocess.DEVNULL if cmd[0] == LAUNCHCTL else None) as child:
            try:
                code = child.wait(timeout=left)
            except BaseException:
                stop_worker(child)
                raise
        if code != expected_code:
            raise subprocess.CalledProcessError(code or 1, cmd)

    def fenced():
        for writer in writers:
            # launchctl returns ESRCH (113, service not found) for an unloaded label.
            run(LAUNCHCTL, "print", f"{DOMAIN}/{writer}", expected_code=113)

    def pair():
        raw = (work / "pair.json").read_bytes()
        data = json.loads(raw)
        if data["freeze"] != freeze or data["source_version"] != 9 or not data["scope"]:
            raise ValueError("Backup scope, freeze or source version mismatch")
        for name in ("pg.dump", "redis.rdb", "old.jar"):
            path = work / name
            if not path.stat().st_size or digest(path) != data[name]:
                raise ValueError(f"Missing or mismatched {name}")
        return hashlib.sha256(raw).hexdigest()

    def interrupted(*_):
        raise InterruptedError()

    signal.signal(signal.SIGTERM, interrupted)
    try:
        report("preflight")
        if digest(Path(jar)) != expected:
            raise ValueError("Target digest or maintenance driver invalid")
        run(sys.executable, str(EXPORTER), "--preflight-v11")
        for writer in writers:
            run(LAUNCHCTL, "print", f"{DOMAIN}/{writer}")
        os.environ["SITE_SHA256"] = digest(Path(site))
        receipt["site_sha256"] = os.environ["SITE_SHA256"]
        run(*driver, "preflight")
        report("await-takeover")
        while not (work / "proceed").exists():
            if time.monotonic() >= deadline:
                raise subprocess.TimeoutExpired("takeover", int(timeout))
            time.sleep(0.5)
        if (work / "proceed").read_text().strip() != freeze:
            raise ValueError("Wrong takeover receipt")
        report("drain")
        # The driver keeps the v9 schedule lock until bootout has completed.
        with subprocess.Popen([*driver, "drain"], start_new_session=True,
                              stdin=subprocess.DEVNULL) as drain:
            try:
                while not (work / "drained").exists():
                    if drain.poll() is not None:
                        raise subprocess.CalledProcessError(drain.returncode or 1, driver)
                    if time.monotonic() >= deadline:
                        raise subprocess.TimeoutExpired(driver, int(timeout))
                    time.sleep(0.2)
                report("fence")
                for writer in writers:
                    run(LAUNCHCTL, "bootout", "--wait", f"{DOMAIN}/{writer}")
                fenced()
                (work / "fenced").touch()
                if drain.wait(timeout=max(0, deadline - time.monotonic())):
                    raise subprocess.CalledProcessError(drain.returncode, driver)
            finally:
                if drain.poll() is None:
                    stop_worker(drain)
        for phase in ("verify-frozen", "backup", "verify-restore", "export", "migrate-10",
                      "verify-10", "migrate-11", "verify-11"):
            report(phase)
            fenced()
            if phase == "verify-restore":
                receipt["pair_sha256"] = pair()
            if phase in ("migrate-10", "migrate-11") and pair() != receipt["pair_sha256"]:
                raise ValueError("Backup pair changed")
            run(*driver, phase)
            if phase in ("verify-restore", "verify-10", "verify-11"):
                evidence = json.loads((work / f"{phase}.json").read_text())
                version = {"verify-restore": 9, "verify-10": 10, "verify-11": 11}[phase]
                if (evidence["freeze"] != freeze or evidence["version"] != version
                        or evidence["pair_sha256"] != receipt["pair_sha256"]):
                    raise ValueError("Unverified checkpoint")
        fenced()
        if digest(Path(jar)) != expected:
            raise ValueError("Release changed during outage")
        report("verified-11-writers-stopped")
        while not (work / "decision").exists():
            if time.monotonic() >= deadline:
                raise subprocess.TimeoutExpired("decision", int(timeout))
            time.sleep(.5)
        action, token = (work / "decision").read_text().split()
        if token != freeze or action not in ("activate", "recover"):
            raise ValueError("Invalid handoff")
        fenced()
        if pair() != receipt["pair_sha256"]:
            raise ValueError("Backup pair changed")
        report(action)
        run(*driver, action)
        report(action + "-ready-ingress-closed", 0)
        return 0
    except subprocess.TimeoutExpired:
        code = 124
    except subprocess.CalledProcessError as error:
        code = error.returncode if error.returncode > 0 else 128 - error.returncode
    except InterruptedError:
        code = 143
    except Exception as error:
        print(type(error).__name__, file=sys.stderr)
        code = 1
    report(receipt["phase"], code)
    return code


def recover_stopped(work, freeze, timeout):
    """Explicit offline rescue after a failed watch; never retry an ambiguous handoff."""
    os.chdir(work)
    previous = json.loads(Path("status.json").read_text())
    if (freeze != previous["freeze"] or previous["exit"] in (None, 0)
            or previous["phase"] not in {"export", "migrate-10", "verify-10", "migrate-11",
                                          "verify-11", "verified-11-writers-stopped"}
            or Path("cleanup-unknown").exists() or Path("writer-attempted").exists() or Path("decision").exists()):
        raise ValueError("Not a confirmed pre-start failure; reconcile offline")
    command = plistlib.loads(Path("watch.plist").read_bytes())["ProgramArguments"]
    site, jar = command[4:6]
    if digest(Path(site)) != previous["site_sha256"] or digest(Path("pair.json")) != previous["pair_sha256"]:
        raise ValueError("Changed site or backup receipt")
    pair = json.loads(Path("pair.json").read_text())
    for name in ("pg.dump", "redis.rdb", "old.jar"):
        if digest(Path(name)) != pair[name]:
            raise ValueError("Changed backup artifact")
    for writer in previous["writers"]:
        if subprocess.run([LAUNCHCTL, "print", f"{DOMAIN}/{writer}"], capture_output=True).returncode != 113:
            raise ValueError("Old writer not fenced")
    with Path("decision").open("x") as out:
        print("recover", freeze, file=out)
    os.environ.update(KODEX_MIGRATION_CLASSPATH=jar, FREEZE_ID=freeze, KODEX_SITE=site,
                      SITE_SHA256=previous["site_sha256"], TARGET_SHA256=previous["target_sha256"])
    previous.update(phase="recover", exit=None, updated=int(time.time()), pid=os.getpid(),
                    deadline=int(time.time()) + timeout)
    Path("status.json").write_text(json.dumps(previous))
    with subprocess.Popen([sys.executable, str(EXPORTER.with_name("site-v11.py")), "recover"],
                          stdin=subprocess.DEVNULL, start_new_session=True) as proc:
        try:
            code = proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            stop_worker(proc)
            code = 124
    previous.update(phase="recover-ready-ingress-closed" if code == 0 else "recover", exit=code,
                    updated=int(time.time()))
    Path("status.json").write_text(json.dumps(previous))
    with Path("history.jsonl").open("a") as out:
        print(json.dumps(previous), file=out)
    return code


if __name__ == "__main__":
    os.umask(0o077)
    if sys.argv[1:2] == ["_run"]:
        sys.exit(supervise(*sys.argv[2:]))
    if sys.argv[1:2] == ["recover-stopped"]:
        rescue = argparse.ArgumentParser()
        rescue.add_argument("--work", type=Path, required=True)
        rescue.add_argument("--freeze", required=True)
        rescue.add_argument("--timeout", type=int, required=True)
        request = rescue.parse_args(sys.argv[2:])
        if request.timeout <= 0:
            rescue.error("Supply a positive timeout")
        sys.exit(recover_stopped(request.work, request.freeze, request.timeout))
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--site", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--writer", action="append", required=True)
    parser.add_argument("--timeout", type=int, required=True, help="Total seconds including takeover")
    args = parser.parse_args()
    if args.timeout <= 0 or any(not w or "/" in w for w in args.writer):
        parser.error("Supply a positive deadline and bare launchd writer labels")
    submit(args)
