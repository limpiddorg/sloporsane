#!/bin/bash
# Run as the guest user, not root. Exercise the shipped launcher without an LLM.
set -eu
missing=()
for command in Xtigervnc xauth mcookie dbus-run-session dbus-update-activation-environment \
    xfce4-session xfwm4 xfce4-panel xfce4-terminal firefox thunar mousepad ristretto atril \
    xdg-open xdg-mime xdotool wmctrl ffmpeg; do
    command -v "$command" >/dev/null || missing+=("$command")
done
if ((${#missing[@]})); then
    echo "Missing desktop components: ${missing[*]}" >&2
    exit 1
fi
root=$(realpath "$(dirname "$0")/../../..")
mkdir -p "$root/build-ai"
testdir=$(mktemp -d "$root/build-ai/guest-desktop-XXXXXX")
trap 'rm -rf "$testdir"' EXIT
mkdir "$testdir/workspace" "$testdir/screen"
cd "$testdir/workspace"

# Bash stands in for the stdio controller. The launcher also ends on display or
# session failure, so insist that the controller reached its last assertion.
timeout 60 dbus-run-session -- bash "$root/src/daemon/desktop/start.sh" "$testdir/screen" /bin/bash <<'CHECK' &
set -eu
trap 'echo "Desktop smoke check failed: $BASH_COMMAND" >&2' ERR
window() {
    for ((attempt=0; attempt<120; attempt++)); do
        wmctrl -lx | grep -Fiq " $1" && return
        sleep 0.1
    done
    echo "Missing $1 window" >&2
    wmctrl -lx >&2
    exit 1
}
test "$(xdotool getdisplaygeometry)" = '1440 900'
window xfce4-panel
window xfce4-terminal
terminal=$(wmctrl -lpx | awk '/xfce4-terminal\./ {print $3; exit}')
for child in $(<"/proc/$terminal/task/$terminal/children"); do
    if [[ $(readlink "/proc/$child/cwd") == "$PWD" ]]; then workspace_ok=1; fi
done
test "${workspace_ok:-0}" = 1
test "$(xdg-mime query default x-scheme-handler/http)" = firefox.desktop
test "$(xdg-mime query default x-scheme-handler/https)" = firefox.desktop
test "$(xdg-mime query default application/pdf)" = atril.desktop
test "$(find "$XDG_CONFIG_HOME/xfce4/panel" -name '*.desktop' | wc -l)" = 6

# A browser window title alone doesn't prove the welcome modal isn't blocking it.
echo "<body onload=\"document.title='Guest page'\" onkeydown=\"document.title='Guest input'\">Test</body>" > page.html
xdg-open "$PWD/page.html" </dev/null &
window 'Guest page'
wmctrl -a 'Guest page'
xdotool key x
window 'Guest input'
test -f "$XDG_RUNTIME_DIR/firefox/prefs.js"
if grep -q 'termsofuse.accepted' "$XDG_RUNTIME_DIR/firefox/prefs.js"; then exit 1; fi

echo 'Guest test' > sample.txt
ffmpeg -nostdin -loglevel error -f x11grab -i "$DISPLAY" -frames:v 1 screen.png
for path in . sample.txt screen.png; do xdg-open "$PWD/$path" </dev/null & done
window thunar
window mousepad
window ristretto
atril </dev/null &
window atril
touch passed
CHECK
guest=$!
wait "$guest"
# Stop remaining apps in timeout's process group before deleting their profile.
kill -KILL -- -"$guest" 2>/dev/null || true
test -f passed || { echo 'Desktop launcher exited before the smoke checks completed' >&2; exit 1; }
