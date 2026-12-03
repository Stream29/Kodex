# Kodex launcher for Linux desktops

With a current native `kodex`, Google Chrome, and Python 3 installed, run this
from the repository root:

```sh
python3 app/web/host/linux-desktop/install.py
# Or point to an installed executable that isn't on your shell's PATH:
python3 app/web/host/linux-desktop/install.py ~/.local/bin/kodex
```

The installer creates a **Kodex** launcher for `kodex app` under
`${XDG_DATA_HOME:-$HOME/.local/share}/applications` and its icon under
`icons/hicolor/scalable/apps` in the same data directory. It records the
absolute executable path so the desktop session does not need your shell's
`PATH`. Rerun the command to update the entry and icon or change the path.
If the executable path contains `%`, pass a path to a symlink without `%`.
To uninstall, unpin the launcher and remove these two files from that data
directory:

- `applications/chrome-127.0.0.1__kodex-launch-Default.desktop`
- `icons/hicolor/scalable/apps/kodex-app.svg`

The filename matches the Wayland app ID Chrome derives from Kodex's
loopback `/kodex-launch` URL, including when the window opens at Connect &
Sign In. Pin this launcher, not a previous generic Chrome window entry.
The installer does not change the separate `io.github.stream29.Kodex.desktop`
notification entry.

To test installation, update, and launch in a temporary data directory, run
`sh app/web/host/linux-desktop/test_install.sh` with `desktop-file-validate`,
`dbus-run-session`, and `gio` installed.
