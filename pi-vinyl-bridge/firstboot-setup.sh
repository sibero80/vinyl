#!/usr/bin/env bash
set -euo pipefail

DONE_FLAG="/var/lib/vinyl-firstboot.done"
if [ -f "$DONE_FLAG" ]; then
    exit 0
fi

echo "[vinyl-firstboot] Starting one-time Pi Zero W VinylBridge setup..."
rfkill unblock all || true

# Wait up to 90s for DNS/network on first boot
for _ in $(seq 1 45); do
    if getent hosts deb.debian.org >/dev/null 2>&1; then
        break
    fi
    sleep 2
done

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends bluez bluez-alsa-utils alsa-utils libasound2-dev gcc python3-dbus python3-gi

echo "[vinyl-firstboot] Compiling vinyl_bridge..."
gcc -O2 -Wall -Wextra /opt/vinyl-bridge/vinyl_bridge.c -lasound -lpthread -lm -o /opt/vinyl-bridge/vinyl_bridge

echo "[vinyl-firstboot] Configuring BlueZ & BlueALSA A2DP Sink..."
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
cp /opt/vinyl-bridge/vinyl-bridge.conf /etc/vinyl-bridge.conf

systemctl daemon-reload
systemctl disable --now bluealsa-aplay.service || true
systemctl restart bluetooth
systemctl enable --now bluealsa
systemctl enable --now vinyl-bt-agent
systemctl enable --now vinyl-bridge

touch "$DONE_FLAG"
systemctl disable vinyl-firstboot.service || true
echo "[vinyl-firstboot] Setup complete!"
