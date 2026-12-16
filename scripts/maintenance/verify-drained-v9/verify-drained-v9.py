"""Read-only verifier for one pre-staged 0.14.4 writer. No JVM attach or store access."""
import argparse
import os
from pathlib import Path
import re
import socket
import stat
import sys
import time


def verify():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("instance")
    parser.add_argument("--once", action="store_true", help="do not wait under the supervisor's deadline")
    args = parser.parse_args()
    root = args.directory
    info = root.lstat()
    if not root.is_absolute() or info.st_uid != os.getuid() or info.st_mode != (stat.S_IFDIR | 0o700):
        raise ValueError("expected an absolute private drain directory")
    freeze = os.getenv("FREEZE_ID", "")
    if not all(re.fullmatch("[0-9a-f]{32}", value) for value in (args.instance, freeze)):
        raise ValueError("invalid freeze or instance")
    instance, pid = (root / "instance").read_text().split()
    if instance != args.instance or not pid.isdecimal() or int(pid) <= 1:
        raise ValueError("wrong writer instance")
    expected = f"v9-drained {instance} {pid} {freeze}\n".encode()
    while True:
        if (root / "request").read_bytes() != freeze.encode():
            raise ValueError("wrong freeze request")
        if (root / "unresolved").exists():
            raise ValueError("unresolved v9 remote operation")
        with socket.socket(socket.AF_UNIX) as peer:
            peer.settimeout(3)
            try:
                peer.connect(str(root / "proof.sock"))
            except FileNotFoundError:
                if args.once:
                    raise ValueError("no drain confirmation") from None
                os.kill(int(pid), 0)  # existence check only; no signal delivered
                time.sleep(0.2)
                continue
            if sys.platform == "darwin" and peer.getsockopt(0, 2) != int(pid):  # SOL_LOCAL, LOCAL_PEERPID
                raise ValueError("wrong proof socket owner")
            with peer.makefile("rb") as stream:
                if stream.read(len(expected) + 1) != expected:
                    raise ValueError("wrong or incomplete drain confirmation")
        print(f"v9-drained instance={instance} pid={pid} freeze={freeze}")
        return


if __name__ == "__main__":
    try:
        verify()
    except (OSError, ValueError) as error:
        sys.exit(f"v9 drain unconfirmed: {error}")
