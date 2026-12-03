"""Install or update the per-user Kodex Linux desktop entry and icon."""

import argparse
import os
import shutil
from pathlib import Path

DESKTOP_FILE = "chrome-127.0.0.1__kodex-launch-Default.desktop"
ASSETS = Path(__file__).resolve().parent


def desktop_exec_argument(path):
    # Exec quoting is applied after desktop-entry string unescaping.
    quoted = "".join("\\" + char if char in '"`$\\' else char for char in path)
    return '"' + quoted.replace("\\", "\\\\") + '"'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kodex", nargs="?", help="path to the installed kodex (default: search PATH)")
    args = parser.parse_args()
    binary = args.kodex if args.kodex is not None else shutil.which("kodex")
    if not binary:
        parser.error("kodex was not found on PATH; supply the path to the installed binary")
    # Keep a symlink path intact so replacing its target does not stale the entry.
    binary = os.path.abspath(os.path.expanduser(binary))
    if not Path(binary).is_file() or not os.access(binary, os.X_OK):
        parser.error("the supplied kodex path is not an executable file")
    if any(ord(char) < 32 or ord(char) == 127 for char in binary):
        parser.error("the kodex path must not contain control characters")
    if "%" in binary:
        parser.error("the desktop executable path must not contain %; supply a symlink with a different path")

    data_home = Path(os.environ.get("XDG_DATA_HOME", ""))
    if not data_home.is_absolute():
        data_home = Path.home() / ".local/share"
    entry = data_home / "applications" / DESKTOP_FILE
    icon = data_home / "icons/hicolor/scalable/apps/kodex-app.svg"
    text = (ASSETS / DESKTOP_FILE).read_text(encoding="utf-8")
    text = text.replace("\nExec=kodex app\n", f"\nExec={desktop_exec_argument(binary)} app\n")
    icon.parent.mkdir(parents=True, exist_ok=True)
    entry.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(ASSETS / icon.name, icon)
    entry.write_text(text, encoding="utf-8")
    print(f"Installed {entry} and {icon}")


if __name__ == "__main__":
    main()
