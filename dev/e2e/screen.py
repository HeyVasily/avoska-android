"""Reads the screen through the :e2e APK, which runs on the device for the whole run."""

import os
from time import monotonic

from dev.e2e.device import waits

SCREENS = "app.avoska.e2e.screens"
READ = "timeout 12 nc -w 2 127.0.0.1 21099 </dev/null"
START = f"nohup am instrument -w {SCREENS}/.ScreenReader >/dev/null 2>&1 </dev/null &"
# A reader that has not answered this long after its start is started again.
START_LIMIT = 10


class ScreenReader:
    def __init__(self, device, log):
        self.device = device
        self.log = log
        self.started = None

    def install(self):
        self.device.adb("uninstall", SCREENS)
        self.device.require("install", "-t", os.environ["SCREENS_APK"], timeout=300)

    def read(self):
        """The active window's elements as XML, or None, starting the reader when it is not there."""
        raw = self.device.read(READ)
        # A screen that keeps changing is the reader's answer, not its failure.
        if raw is not None and raw.startswith(("<", "busy")):
            self.started = None
            return raw
        waits.failure(["screen reader"], raw or "no answer")
        if self.started is None or monotonic() - self.started > START_LIMIT:
            self.log("device: starting the screen reader")
            self.device.adb("shell", START)
            self.started = monotonic()
        return None
