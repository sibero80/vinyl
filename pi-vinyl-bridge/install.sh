#!/usr/bin/env bash
# Idempotent one-command installer for Raspberry Pi Zero W / Zero 2 W (Raspberry Pi OS Bookworm/Bullseye)
set -euo pipefail

if [ "${EUID}" -ne 0 ]; then
    echo "Please run as root: sudo $0"
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Detect boot partition layout (Bookworm uses /boot/firmware, Bullseye uses /boot)
if [ -f /boot/firmware/config.txt ]; then
    BOOT_DIR="/boot/firmware"
elif [ -f /boot/config.txt ]; then
    BOOT_DIR="/boot"
else
    echo "Error: Could not find config.txt in /boot/firmware or /boot"
    exit 1
fi

CFG="$BOOT_DIR/config.txt"
CMDLINE="$BOOT_DIR/cmdline.txt"
REBOOT_NEEDED=0

ensure_cfg_line() {
    local key="$1"
    if ! grep -qE "^[[:space:]]*${key}([[:space:]]|\$)" "$CFG"; then
        echo "$key" >> "$CFG"
        REBOOT_NEEDED=1
    fi
}

echo "[vinyl-install] Configuring boot overlays in $CFG..."
ensure_cfg_line "dtoverlay=dwc2"
ensure_cfg_line "dtparam=spi=on"
ensure_cfg_line "dtparam=audio=off"

if [ -f "$CMDLINE" ] && ! grep -qw "modules-load=dwc2" "$CMDLINE"; then
    cp "$CMDLINE" "${CMDLINE}.bak"
    sed -i 's/rootwait/rootwait modules-load=dwc2/' "$CMDLINE"
    if ! grep -qw "modules-load=dwc2" "$CMDLINE"; then
        sed -i '1s/$/ modules-load=dwc2/' "$CMDLINE"
    fi
    REBOOT_NEEDED=1
fi

echo "[vinyl-install] Installing system packages..."
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends \
    bluez bluez-alsa-utils alsa-utils libasound2-dev gcc python3-dbus python3-gi

echo "[vinyl-install] Installing VinylBridge files to /opt/vinyl-bridge..."
mkdir -p /opt/vinyl-bridge
cp "$SCRIPT_DIR/vinyl_bridge.c" /opt/vinyl-bridge/vinyl_bridge.c
cp "$SCRIPT_DIR/setup-usb-gadget.sh" /opt/vinyl-bridge/setup-usb-gadget.sh
cp "$SCRIPT_DIR/bt_auto_agent.py" /opt/vinyl-bridge/bt_auto_agent.py
cp "$SCRIPT_DIR/pair-lp.sh" /opt/vinyl-bridge/pair-lp.sh
cp "$SCRIPT_DIR/vinyl-bt-agent.service" /opt/vinyl-bridge/vinyl-bt-agent.service
cp "$SCRIPT_DIR/vinyl-bridge.service" /opt/vinyl-bridge/vinyl-bridge.service
chmod +x /opt/vinyl-bridge/setup-usb-gadget.sh /opt/vinyl-bridge/bt_auto_agent.py /opt/vinyl-bridge/pair-lp.sh

if [ ! -f /etc/vinyl-bridge.conf ]; then
    cp "$SCRIPT_DIR/vinyl-bridge.conf" /etc/vinyl-bridge.conf
    echo "[vinyl-install] Created /etc/vinyl-bridge.conf"
else
    echo "[vinyl-install] Preserved existing /etc/vinyl-bridge.conf"
fi

echo "[vinyl-install] Compiling vinyl_bridge..."
gcc -O2 -Wall -Wextra /opt/vinyl-bridge/vinyl_bridge.c -lasound -lpthread -lm -o /opt/vinyl-bridge/vinyl_bridge

echo "[vinyl-install] Configuring BlueZ & BlueALSA A2DP Sink..."
cat > /etc/bluetooth/main.conf <<'EOF'
[General]
Name = VinylBridge
Class = 0x20041C
DiscoverableTimeout = 0
PairableTimeout = 0
JustWorksRepairing = always
AlwaysPairable = true

[Policy]
AutoEnable = true
EOF

mkdir -p /etc/systemd/system/bluealsa.service.d
cat > /etc/systemd/system/bluealsa.service.d/override.conf <<'EOF'
[Service]
ExecStart=
ExecStart=/usr/bin/bluealsa -S --keep-alive=5 -p a2dp-sink
EOF

cp /opt/vinyl-bridge/vinyl-bt-agent.service /etc/systemd/system/vinyl-bt-agent.service
cp /opt/vinyl-bridge/vinyl-bridge.service /etc/systemd/system/vinyl-bridge.service

systemctl daemon-reload
systemctl disable --now bluealsa-aplay.service 2>/dev/null || true
systemctl restart bluetooth
systemctl enable --now bluealsa
systemctl enable --now vinyl-bt-agent
systemctl enable --now vinyl-bridge

echo ""
echo "[vinyl-install] Done!"
if [ "$REBOOT_NEEDED" -eq 1 ]; then
    echo "IMPORTANT: Boot overlays (dwc2/spi) were updated. Reboot once now:"
    echo "  sudo reboot"
else
    echo "Check status with: journalctl -u vinyl-bridge -u vinyl-bt-agent -f"
fi
