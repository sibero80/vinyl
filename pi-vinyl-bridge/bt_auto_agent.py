#!/usr/bin/env python3
"""Headless Bluetooth Just-Works auto-pairing agent for LP turntables (NoInputNoOutput)."""

import dbus
import dbus.service
import dbus.mainloop.glib
from gi.repository import GLib
import subprocess
import time

AGENT_PATH = "/org/vinylviz/bt_agent"


class AutoAgent(dbus.service.Object):
    @dbus.service.method("org.bluez.Agent1", in_signature="", out_signature="")
    def Release(self):
        pass

    @dbus.service.method("org.bluez.Agent1", in_signature="os", out_signature="")
    def AuthorizeService(self, device, uuid):
        return

    @dbus.service.method("org.bluez.Agent1", in_signature="o", out_signature="")
    def RequestAuthorization(self, device):
        return

    @dbus.service.method("org.bluez.Agent1", in_signature="ou", out_signature="")
    def RequestConfirmation(self, device, passkey):
        return

    @dbus.service.method("org.bluez.Agent1", in_signature="o", out_signature="u")
    def RequestPasskey(self, device):
        return dbus.UInt32(0)

    @dbus.service.method("org.bluez.Agent1", in_signature="o", out_signature="s")
    def RequestPinCode(self, device):
        return "0000"

    @dbus.service.method("org.bluez.Agent1", in_signature="os", out_signature="")
    def DisplayPinCode(self, device, pincode):
        pass

    @dbus.service.method("org.bluez.Agent1", in_signature="ouq", out_signature="")
    def DisplayPasskey(self, device, passkey, entered):
        pass

    @dbus.service.method("org.bluez.Agent1", in_signature="", out_signature="")
    def Cancel(self):
        pass


def main():
    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
    bus = dbus.SystemBus()

    for _ in range(30):
        try:
            obj = bus.get_object("org.bluez", "/org/bluez")
            mgr = dbus.Interface(obj, "org.bluez.AgentManager1")
            AutoAgent(bus, AGENT_PATH)
            mgr.RegisterAgent(AGENT_PATH, "NoInputNoOutput")
            mgr.RequestDefaultAgent(AGENT_PATH)
            break
        except Exception:
            time.sleep(1)

    # Ensure adapter is powered; only advertise/pair if no devices are paired yet
    subprocess.run(["bluetoothctl", "power", "on"], check=False)
    paired = subprocess.run(
        ["bluetoothctl", "devices", "Paired"],
        capture_output=True, text=True, check=False
    )
    has_paired = bool(paired.stdout.strip())
    if has_paired:
        subprocess.run(["bluetoothctl", "discoverable", "off"], check=False)
        subprocess.run(["bluetoothctl", "pairable", "off"], check=False)
    else:
        subprocess.run(["bluetoothctl", "pairable", "on"], check=False)
        subprocess.run(["bluetoothctl", "discoverable", "on"], check=False)

    GLib.MainLoop().run()


if __name__ == "__main__":
    main()
