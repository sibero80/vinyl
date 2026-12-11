#!/usr/bin/env bash
set -euo pipefail

GADGET="/sys/kernel/config/usb_gadget/vinyl"
FFS_DIR="/dev/ffs-vinyl"

modprobe libcomposite || true
hciconfig hci0 lp RSWITCH 2>/dev/null || true
mountpoint -q /sys/kernel/config || mount -t configfs none /sys/kernel/config

# Tear down stale gadget if restarting
if [ -d "$GADGET" ]; then
    echo "" > "$GADGET/UDC" 2>/dev/null || true
    if mountpoint -q "$FFS_DIR"; then
        umount "$FFS_DIR" 2>/dev/null || umount -l "$FFS_DIR" 2>/dev/null || true
    fi
    rm -f "$GADGET/configs/c.1/ffs.vinyl" 2>/dev/null || true
    rmdir "$GADGET/configs/c.1/strings/0x409" "$GADGET/configs/c.1" 2>/dev/null || true
    rmdir "$GADGET/functions/ffs.vinyl" "$GADGET/strings/0x409" "$GADGET" 2>/dev/null || true
fi

mkdir -p "$GADGET/strings/0x409" "$GADGET/configs/c.1/strings/0x409" "$GADGET/functions/ffs.vinyl"
echo "0x1209" > "$GADGET/idVendor"
echo "0x5649" > "$GADGET/idProduct"
echo "0x0100" > "$GADGET/bcdDevice"
echo "0x0200" > "$GADGET/bcdUSB"

echo "0001" > "$GADGET/strings/0x409/serialnumber"
echo "VinylBridge" > "$GADGET/strings/0x409/manufacturer"
echo "Vinyl BT Audio + LED" > "$GADGET/strings/0x409/product"
echo "VinylBulk" > "$GADGET/configs/c.1/strings/0x409/configuration"
echo "250" > "$GADGET/configs/c.1/MaxPower"

ln -sf "$GADGET/functions/ffs.vinyl" "$GADGET/configs/c.1/"

mkdir -p "$FFS_DIR"
mountpoint -q "$FFS_DIR" || mount -t functionfs vinyl "$FFS_DIR"

/opt/vinyl-bridge/vinyl_bridge &
BRIDGE_PID=$!
trap 'kill "$BRIDGE_PID" 2>/dev/null || true; wait "$BRIDGE_PID" 2>/dev/null || true' TERM INT

# Wait for ep1/ep2 to appear after vinyl_bridge writes descriptors to ep0
for _ in $(seq 1 50); do
    if [ -e "$FFS_DIR/ep1" ] && [ -e "$FFS_DIR/ep2" ]; then
        break
    fi
    sleep 0.1
done

UDC=$(ls /sys/class/udc | head -n1 || true)
if [ -n "$UDC" ] && [ -e "$FFS_DIR/ep1" ]; then
    echo "$UDC" > "$GADGET/UDC"
    echo "[vinyl-gadget] bound UDC $UDC"
else
    echo "[vinyl-gadget] warning: no UDC or ep1/ep2; running UDP fallback"
fi

wait "$BRIDGE_PID"
