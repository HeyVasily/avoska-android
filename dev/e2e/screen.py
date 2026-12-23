"""Screen steps that UI Automator runs on the device, from the :e2e APK."""

import os
import re
import shlex

from dev.e2e.device import Failure, complete_png, waits

SCREENS = "app.avoska.e2e.screens"
RUNNER = f"{SCREENS}/androidx.test.runner.AndroidJUnitRunner"
# The time to start and end the instrumentation, so a step reports its own reason first.
OVERHEAD = 30


class Screen:
    def __init__(self, device, wait, scale):
        self.device = device
        self.wait = wait
        self.scale = scale

    def install(self):
        self.device.adb("uninstall", SCREENS)
        self.device.require("install", "-t", os.environ["SCREENS_APK"], timeout=300)

    def step(self, name, limit, **arguments):
        """Runs one step, once. All its waits share `limit` seconds."""
        arguments = {"class": f"{SCREENS}.{name}", "limitMillis": round(limit * self.scale * 1000), **arguments}
        extras = [part for key, value in arguments.items() for part in ("-e", key, str(value))]
        self.device.require_clear_screen()
        try:
            self.wait(limit + OVERHEAD, f"screen step {name}", self.run, name, extras, (limit + OVERHEAD) * self.scale)
        except (Failure, waits.Timeout):
            # A step cut off here would keep the device's only UiAutomation connection.
            self.device.adb("shell", "am", "force-stop", SCREENS)
            self.keep_evidence(name.partition("#")[2])
            raise

    def run(self, name, extras, timeout):
        """Any answer but success raises, so the wait never repeats the step."""
        _, output = self.device.adb("shell", shlex.join(["am", "instrument", "-w", *extras, RUNNER]), timeout=timeout)
        (self.device.out / "screen-step.txt").write_text(output)
        if re.search(r"^OK \(1 test\)\r?$", output, re.MULTILINE):
            return True
        reason = re.search(r"^1\) .*\n(.*)$", output, re.MULTILINE)
        raise Failure(f"screen step {name}: {reason[1] if reason else output.strip() or 'the instrumentation gave no answer'}")

    def keep_evidence(self, name):
        """The screen and its elements at the failure, as the step saved them."""
        for kind in ("png", "xml"):
            status, raw = self.device.adb("exec-out", "run-as", SCREENS, "cat", f"files/failure.{kind}", binary=True)
            if status == 0 and (complete_png(raw) if kind == "png" else raw.startswith(b"<?xml")):
                (self.device.out / f"{name}.{kind}").write_bytes(raw)
