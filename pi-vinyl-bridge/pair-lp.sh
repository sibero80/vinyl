#!/usr/bin/env bash
# Interactive/one-shot helper to pair & trust an LP turntable by MAC or scan
set -euo pipefail
if [ $# -ge 1 ]; then
    MAC="$1"
    bluetoothctl <<EOF
power on
pair $MAC
trust $MAC
connect $MAC
EOF
else
    echo "Scanning 12 seconds for Bluetooth audio sources..."
    bluetoothctl --timeout 12 scan on
    echo "Discovered devices:"
    bluetoothctl devices
    echo "Run: sudo /opt/vinyl-bridge/pair-lp.sh <AA:BB:CC:DD:EE:FF>"
fi
