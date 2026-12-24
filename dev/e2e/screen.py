"""Reads the screen through the :e2e APK, which runs on the device for the whole run."""

import os

from dev.e2e.device import waits

SCREENS = "app.avoska.e2e.screens"
READ = "timeout 12 nc -w 2 127.0.0.1 21099 </dev/null"
# The device runs the reader again whenever it ends, until this installation of it is gone.
START = (
    f"installed=$(pm path {SCREENS}) || exit 1; "
    f"""nohup sh -c 'while [ "$(pm path {SCREENS})" = "$0" ]; do """
    f"""log -t ScreenReader starting; am instrument -w {SCREENS}/.ScreenReader; sleep 1; done' """
    """"$installed" >/dev/null 2>&1 </dev/null &"""
)


class ScreenReader:
    def __init__(self, device, log):
        self.device = device
        self.log = log
        self.installed = False

    def start(self):
        self.device.adb("uninstall", SCREENS)
        self.device.require("install", "-t", os.environ["SCREENS_APK"], timeout=300)
        self.installed = True
        self.device.require("shell", START)
        self.log("device: started the screen reader")

    def stop(self):
        if not self.installed:
            return
        status, _ = self.device.adb("uninstall", SCREENS)
        if status != 0:
            self.log("device: could not uninstall the screen reader")

    def read(self):
        """The active window's elements as XML, or None."""
        raw = self.device.read(READ)
        if raw is None or raw.startswith("<"):
            return raw
        waits.failure(["screen reader"], raw or "empty answer")
        return None
