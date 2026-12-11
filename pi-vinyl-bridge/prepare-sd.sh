#!/usr/bin/env bash
# Stage VinylBridge onto a freshly flashed Raspberry Pi OS microSD card (boot + rootfs mounts)
# so the Pi Zero W automatically installs & compiles everything on first boot.
set -euo pipefail

if [ "$#" -lt 2 ]; then
    echo "Usage: sudo $0 <BOOT_MOUNT> <ROOTFS_MOUNT>"
    echo "Example: sudo $0 /mnt/bootfs /mnt/rootfs"
    exit 1
fi

BOOT_MNT="$1"
ROOT_MNT="$2"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ ! -f "$BOOT_MNT/config.txt" ] || [ ! -d "$ROOT_MNT/etc/systemd/system" ]; then
    echo "Error: Check mount paths. Expected $BOOT_MNT/config.txt and $ROOT_MNT/etc/systemd/system"
    exit 1
fi

CFG="$BOOT_MNT/config.txt"
CMDLINE="$BOOT_MNT/cmdline.txt"

for key in "dtoverlay=dwc2" "dtparam=spi=on" "dtparam=audio=off"; do
    if ! grep -qE "^[[:space:]]*${key}([[:space:]]|\$)" "$CFG"; then
        echo "$key" >> "$CFG"
    fi
done

if [ -f "$CMDLINE" ] && ! grep -qw "modules-load=dwc2" "$CMDLINE"; then
    sed -i 's/rootwait/rootwait modules-load=dwc2/' "$CMDLINE"
    if ! grep -qw "modules-load=dwc2" "$CMDLINE"; then
        sed -i '1s/$/ modules-load=dwc2/' "$CMDLINE"
    fi
fi

mkdir -p "$ROOT_MNT/opt/vinyl-bridge"
cp "$SCRIPT_DIR/vinyl_bridge.c" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/vinyl-bridge.conf" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/setup-usb-gadget.sh" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/bt_auto_agent.py" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/pair-lp.sh" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/firstboot-setup.sh" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/vinyl-firstboot.service" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/vinyl-bt-agent.service" "$ROOT_MNT/opt/vinyl-bridge/"
cp "$SCRIPT_DIR/vinyl-bridge.service" "$ROOT_MNT/opt/vinyl-bridge/"
chmod +x "$ROOT_MNT/opt/vinyl-bridge/"*.sh "$ROOT_MNT/opt/vinyl-bridge/bt_auto_agent.py"

cp "$SCRIPT_DIR/vinyl-firstboot.service" "$ROOT_MNT/etc/systemd/system/vinyl-firstboot.service"
mkdir -p "$ROOT_MNT/etc/systemd/system/multi-user.target.wants"
ln -sf /etc/systemd/system/vinyl-firstboot.service \
    "$ROOT_MNT/etc/systemd/system/multi-user.target.wants/vinyl-firstboot.service"

echo "[prepare-sd] Staged VinylBridge onto $BOOT_MNT and $ROOT_MNT."
echo "Make sure Wi-Fi & SSH are configured via Raspberry Pi Imager (or wpa_supplicant.conf + empty 'ssh' file on bootfs)"
echo "so vinyl-firstboot.service can apt-install BlueALSA on first boot."
