#!/bin/bash
# Invoked by the daemon inside a private dbus-run-session and process group.
set -eu
umask 077
export XDG_RUNTIME_DIR="$1" XDG_CONFIG_HOME="$1/config" XDG_CACHE_HOME="$1/cache" XDG_DATA_HOME="$1/data"
export XAUTHORITY="$1/Xauthority"
mkdir -p "$XDG_CONFIG_HOME" "$XDG_CACHE_HOME" "$XDG_DATA_HOME"
# The server reads the cookie, not the record's display number. Add the actual
# client record after -displayfd atomically allocates a free local display.
cookie=$(/usr/bin/mcookie)
touch "$XAUTHORITY" "$1/display"
printf 'add :0 . %s\n' "$cookie" | /usr/bin/xauth -q -f "$XAUTHORITY"
/usr/bin/Xtigervnc -displayfd 3 -geometry 1152x800 -depth 24 -nolisten tcp -noreset \
    -auth "$XAUTHORITY" -rfbport -1 -AcceptKeyEvents=0 -AcceptPointerEvents=0 \
    3>"$1/display" </dev/null >&2 &
xserver=$!
until read -r number < "$1/display"; do
    kill -0 "$xserver"
    sleep 0.03
done
export DISPLAY=":$number"
printf 'add %s . %s\n' "$DISPLAY" "$cookie" | /usr/bin/xauth -q -f "$XAUTHORITY"
unset cookie
# D-Bus starts before the display number is known. Its activated services
# (notably xfconfd) must not fall back to another desktop's profile.
/usr/bin/dbus-update-activation-environment DISPLAY XAUTHORITY XDG_RUNTIME_DIR XDG_CONFIG_HOME XDG_CACHE_HOME XDG_DATA_HOME
/usr/bin/xfce4-session </dev/null >&2 &
session=$!
/usr/bin/xfce4-terminal --disable-server --working-directory="$PWD" </dev/null >&2 &
"$2" <&0 &
controller=$!
wait -n "$controller" "$session" "$xserver" || true
kill "$controller" "$session" "$xserver" 2>/dev/null || true
