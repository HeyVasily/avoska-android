#!/usr/bin/env python3
"""Collect guest memory diagnostics while an emulator workload runs."""

import subprocess
import sys
import time
from pathlib import Path


GUEST_MEMORY = "date '+%m-%d %H:%M:%S.%N'; cat /proc/meminfo"
PHASES = {
    "installed": "PackageManager: installation completed for package:app.avoska.",
    "syncthing-start": "AvoskaEngine: Syncthing started:",
    "download-1": "AvoskaEngine: Download published,",
    "download-2": "AvoskaEngine: Download published,",
}


def snapshot(out, phase, marker=""):
    with (out / f"{phase}.txt").open("w") as log:
        print(marker, file=log, flush=True)
        for command in (
            GUEST_MEMORY,
            "dumpsys meminfo -s --local app.avoska",
            "dumpsys meminfo --oom",
        ):
            print(f"\n$ {command}", file=log, flush=True)
            try:
                result = subprocess.run(
                    ["adb", "shell", command], stdout=log, stderr=subprocess.STDOUT, timeout=10
                )
                if result.returncode:
                    print(f"adb exited with {result.returncode}", file=log, flush=True)
            except subprocess.TimeoutExpired:
                print("adb timed out", file=log, flush=True)


def run(capture, out, command):
    out.mkdir(parents=True, exist_ok=True)
    with capture.open(errors="replace") as events, (out / "proc-meminfo.txt").open("w") as log:
        # The emulator keeps writing to this file even when the harness clears device logcat.
        events.seek(0, 2)
        sampler = subprocess.Popen(
            ["adb", "shell", f"while true; do {GUEST_MEMORY}; sleep 0.5; done"],
            stdout=log, stderr=subprocess.STDOUT,
        )
        try:
            snapshot(out, "before-test")
            remaining = PHASES.copy()
            with subprocess.Popen(command) as workload:
                while True:
                    for line in events.readlines():
                        for phase, marker in remaining.items():
                            if marker in line:
                                break
                        else:
                            continue
                        del remaining[phase]
                        snapshot(out, phase, line.rstrip())
                    status = workload.poll()
                    if status is not None:
                        return status
                    time.sleep(0.25)
        finally:
            sampler.terminate()
            sampler.wait()


if __name__ == "__main__":
    capture_path, output_path, *workload_command = sys.argv[1:]
    sys.exit(run(Path(capture_path), Path(output_path), workload_command))
