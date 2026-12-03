#!/bin/sh
set -eu

assets=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export HOME="$work/home" KODEX_INSTALL_PROBE="$work/args" XDG_RUNTIME_DIR="$work/run"
unset XDG_DATA_HOME DISPLAY WAYLAND_DISPLAY DBUS_SESSION_BUS_ADDRESS
mkdir -p "$work/bin"
mkdir -m 700 "$XDG_RUNTIME_DIR"
notification_id=io.github.stream29.Kodex.desktop
app_id=chrome-127.0.0.1__kodex-launch-Default

fixture_executable() {
    cat > "$1" <<'EOF'
#!/bin/sh
printf '%s\n' "$#" "$1" > "$KODEX_INSTALL_PROBE"
EOF
    chmod +x "$1"
}

desktop-file-validate "$assets/$app_id.desktop"
fixture_executable "$work/bin/kodex"
PATH="$work/bin:$PATH" python3 "$assets/install.py"
entry="$HOME/.local/share/applications/$app_id.desktop"
desktop-file-validate "$entry"
grep -Fx "Exec=\"$work/bin/kodex\" app" "$entry"

export XDG_DATA_HOME="$work/isolated data"
entry="$XDG_DATA_HOME/applications/$app_id.desktop"
icon="$XDG_DATA_HOME/icons/hicolor/scalable/apps/kodex-app.svg"
notification="$XDG_DATA_HOME/applications/$notification_id"
mkdir -p "$(dirname -- "$entry")"
printf '%s\n' 'untouched notification fixture' > "$notification"
cp "$notification" "$work/expected-notification"

alias_path="$work/bin/Kodex with spaces, \$ and \"quotes\""
ln -s "$work/bin/kodex" "$alias_path"
python3 "$assets/install.py" "$alias_path"
desktop-file-validate "$entry"
grep -Fx "StartupWMClass=$app_id" "$entry"
cmp "$assets/kodex-app.svg" "$icon"
cmp "$work/expected-notification" "$notification"

# Test the installed absolute Exec with no kodex on PATH. GLib launches asynchronously.
PATH=/usr/bin:/bin dbus-run-session -- gio launch "$entry"
for n in $(seq 1 100); do
    [ ! -s "$KODEX_INSTALL_PROBE" ] || break
    sleep .02
done
printf '1\napp\n' > "$work/expected-args"
cmp "$work/expected-args" "$KODEX_INSTALL_PROBE"

printf '%s\n' 'old icon' > "$icon"
python3 "$assets/install.py" "$work/bin/kodex"
desktop-file-validate "$entry"
grep -Fx "Exec=\"$work/bin/kodex\" app" "$entry"
cmp "$assets/kodex-app.svg" "$icon"
cmp "$work/expected-notification" "$notification"
