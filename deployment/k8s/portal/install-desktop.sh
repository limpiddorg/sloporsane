#!/bin/bash
# Ubuntu 24.04 guest, run by cloud-init after the initial apt update.
set -eu
export DEBIAN_FRONTEND=noninteractive
apt-get install -y --no-install-recommends ca-certificates curl

# Ubuntu's firefox package installs a Snap launcher. Trust Mozilla's signing
# key only for its own repository and never fall back to the Ubuntu package.
key=$(mktemp)
trap 'rm -f "$key"' EXIT
curl -fsS --retry 3 https://packages.mozilla.org/apt/repo-signing-key.gpg -o "$key"
echo "3ecc63922b7795eb23fdc449ff9396f9114cb3cf186d6f5b53ad4cc3ebfbb11f  $key" | sha256sum -c -
install -Dm644 "$key" /etc/apt/keyrings/mozilla.asc
echo 'deb [signed-by=/etc/apt/keyrings/mozilla.asc] https://packages.mozilla.org/apt mozilla main' > /etc/apt/sources.list.d/mozilla.list
cat > /etc/apt/preferences.d/mozilla <<'EOF'
Package: firefox
Pin: origin packages.mozilla.org
Pin-Priority: 1001

Package: firefox
Pin: release o=Ubuntu
Pin-Priority: -1
EOF
apt-get update -o APT::Update::Error-Mode=any

# No display manager or graphical login. Agents start private sessions on demand.
apt-get install -y --no-install-recommends \
    tigervnc-standalone-server xauth dbus-x11 xfce4-session xfwm4 xfce4-panel xfdesktop4 \
    xfce4-terminal xfce4-settings xfce4-appfinder elementary-xfce-icon-theme xdg-utils \
    firefox/mozilla thunar mousepad ristretto webp-pixbuf-loader atril \
    fonts-dejavu-core fonts-liberation fonts-noto-color-emoji \
    libxcb-xtest0 libxcb-xfixes0 libxkbcommon0 libpng16-16t64 \
    ffmpeg wmctrl xdotool x11-utils x11-xserver-utils
/usr/bin/firefox --version | grep -q '^Mozilla Firefox '
