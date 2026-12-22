#!/bin/bash
# Invoked by the daemon inside a private dbus-run-session and process group.
set -eu
umask 077
export HOME="$1/home" XDG_RUNTIME_DIR="$1" XDG_CONFIG_HOME="$1/config" XDG_CACHE_HOME="$1/cache"
export XDG_DATA_HOME="$1/data" XDG_STATE_HOME="$1/state" XDG_CURRENT_DESKTOP=XFCE XAUTHORITY="$1/Xauthority"
channels="$XDG_CONFIG_HOME/xfce4/xfconf/xfce-perchannel-xml"
mkdir -p "$HOME/Desktop" "$channels" "$XDG_CACHE_HOME" "$XDG_DATA_HOME" "$XDG_STATE_HOME"

# Share a single disposable Firefox profile between the controller, terminal,
# default browser and panel instead of creating per-installation profiles.
export MOZ_LEGACY_PROFILES=1
mkdir -p "$1/firefox" "$XDG_CONFIG_HOME/mozilla/firefox"
ln -s "$XDG_CONFIG_HOME/mozilla" "$HOME/.mozilla"
cat > "$XDG_CONFIG_HOME/mozilla/firefox/profiles.ini" <<EOF
[General]
StartWithLastProfile=1
[Profile0]
Name=default
IsRelative=0
Path=$1/firefox
Default=1
EOF
cat > "$1/firefox/user.js" <<'EOF'
user_pref("browser.aboutwelcome.enabled", false);
user_pref("browser.preonboarding.enabled", false);
// Silence the modal, never set an accepted date or version on the user's behalf.
user_pref("termsofuse.bypassNotification", true);
user_pref("browser.shell.checkDefaultBrowser", false);
user_pref("browser.startup.homepage_override.mstone", "ignore");
user_pref("browser.startup.page", 0);
user_pref("browser.newtabpage.enabled", false);
user_pref("datareporting.healthreport.uploadEnabled", false);
user_pref("datareporting.policy.dataSubmissionEnabled", false);
EOF
cat > "$XDG_CONFIG_HOME/xfce4/helpers.rc" <<'EOF'
WebBrowser=firefox
FileManager=thunar
TerminalEmulator=xfce4-terminal
EOF
cat > "$XDG_CONFIG_HOME/mimeapps.list" <<'EOF'
[Default Applications]
x-scheme-handler/http=firefox.desktop
x-scheme-handler/https=firefox.desktop
text/html=firefox.desktop
application/xhtml+xml=firefox.desktop
inode/directory=thunar.desktop
text/plain=org.xfce.mousepad.desktop
text/markdown=org.xfce.mousepad.desktop
application/json=org.xfce.mousepad.desktop
image/png=org.xfce.ristretto.desktop
image/jpeg=org.xfce.ristretto.desktop
image/webp=org.xfce.ristretto.desktop
image/gif=org.xfce.ristretto.desktop
image/svg+xml=org.xfce.ristretto.desktop
application/pdf=atril.desktop
EOF

# The distribution panel preset prompts to remove plugins not installed on
# a minimal VM. Seed only core plugins and the applications we ship.
cat > "$channels/xfce4-panel.xml" <<'EOF'
<channel name="xfce4-panel" version="1.0">
  <property name="configver" type="int" value="2"/>
  <property name="panels" type="array">
    <value type="int" value="1"/>
    <property name="panel-1" type="empty">
      <property name="position" type="string" value="p=10;x=0;y=0"/>
      <property name="position-locked" type="bool" value="true"/>
      <property name="length" type="uint" value="100"/>
      <property name="size" type="uint" value="40"/>
      <property name="plugin-ids" type="array">
        <value type="int" value="1"/><value type="int" value="2"/>
        <value type="int" value="3"/><value type="int" value="4"/>
        <value type="int" value="5"/><value type="int" value="6"/>
        <value type="int" value="7"/><value type="int" value="8"/>
        <value type="int" value="9"/>
      </property>
    </property>
  </property>
  <property name="plugins" type="empty">
    <property name="plugin-1" type="string" value="applicationsmenu"/>
    <property name="plugin-8" type="string" value="tasklist"/>
    <property name="plugin-9" type="string" value="clock"/>
EOF
id=2
for app in xfce4-terminal thunar firefox org.xfce.mousepad org.xfce.ristretto atril; do
    cat >> "$channels/xfce4-panel.xml" <<EOF
    <property name="plugin-$id" type="string" value="launcher">
      <property name="items" type="array"><value type="string" value="$app.desktop"/></property>
    </property>
EOF
    ((id+=1))
done
echo '  </property></channel>' >> "$channels/xfce4-panel.xml"
# The server reads the cookie, not the record's display number. Add the actual
# client record after -displayfd atomically allocates a free local display.
cookie=$(/usr/bin/mcookie)
touch "$XAUTHORITY" "$1/display"
printf 'add :0 . %s\n' "$cookie" | /usr/bin/xauth -q -f "$XAUTHORITY"
/usr/bin/Xtigervnc -displayfd 3 -geometry "${3:-1440x900}" -depth 24 -nolisten tcp -noreset \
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
/usr/bin/dbus-update-activation-environment DISPLAY XAUTHORITY HOME MOZ_LEGACY_PROFILES XDG_RUNTIME_DIR XDG_CURRENT_DESKTOP \
    XDG_CONFIG_HOME XDG_CACHE_HOME XDG_DATA_HOME XDG_STATE_HOME
/usr/bin/xfce4-session </dev/null >&2 &
session=$!
/usr/bin/xfce4-terminal --disable-server --working-directory="$PWD" </dev/null >&2 &
# Do not present an empty root window to the first screenshot or status call.
if command -v wmctrl >/dev/null; then
    for ((attempt=0; attempt<100; attempt++)); do
        windows=$(wmctrl -lx 2>/dev/null || true)
        [[ $windows == *xfce4-terminal.* && $windows == *xfce4-panel.* ]] && break
        kill -0 "$session" "$xserver"
        sleep 0.05
    done
fi
"$2" <&0 &
controller=$!
wait -n "$controller" "$session" "$xserver" || true
rm -f "$XDG_RUNTIME_DIR/display"
kill "$controller" "$session" "$xserver" 2>/dev/null || true
