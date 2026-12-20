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


def has_connected_device():
    res = subprocess.run(
        ["bluetoothctl", "devices", "Connected"],
        capture_output=True, text=True, check=False
    )
    return bool(res.stdout.strip())


def set_advertising_for_connection_state():
    subprocess.run(["bluetoothctl", "power", "on"], check=False)
    subprocess.run(["bluetoothctl", "system-alias", "VinylBridge"], check=False)
    if has_connected_device():
        subprocess.run(["bluetoothctl", "discoverable", "off"], check=False)
    else:
        # Keep adapter discoverable & pairable whenever idle so transmitters can reconnect
        subprocess.run(["bluetoothctl", "pairable", "on"], check=False)
        subprocess.run(["bluetoothctl", "discoverable", "on"], check=False)


def on_device_properties_changed(interface, changed, invalidated):
    if interface != "org.bluez.Device1":
        return
    if "Connected" in changed:
        if bool(changed["Connected"]):
            subprocess.run(["bluetoothctl", "discoverable", "off"], check=False)
        else:
            set_advertising_for_connection_state()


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

    bus.add_signal_receiver(
        on_device_properties_changed,
        dbus_interface="org.freedesktop.DBus.Properties",
        signal_name="PropertiesChanged",
        arg0="org.bluez.Device1",
    )

    set_advertising_for_connection_state()
    GLib.MainLoop().run()


if __name__ == "__main__":
    main()
