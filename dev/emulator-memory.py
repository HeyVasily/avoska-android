#!/usr/bin/env python3
"""Collect guest memory diagnostics while an emulator workload runs."""

from contextlib import ExitStack, contextmanager
import re
import subprocess
import sys
import time
from pathlib import Path


GUEST_MEMORY = "date '+%m-%d %H:%M:%S.%N'; cat /proc/meminfo"
PHASES = {
    "installed": b"PackageManager: installation completed for package:app.avoska.",
    "syncthing-start": b"AvoskaEngine: Syncthing started:",
    "download-1": b"AvoskaEngine: Download published,",
    "download-2": b"AvoskaEngine: Download published,",
}
KILL = re.compile(r" (lowmemorykiller|lmkd)[^:]*:[ \t]+Kill ")


def warn(message):
    print(f"::warning::Emulator memory diagnostics: {message}", file=sys.stderr)


@contextmanager
def best_effort(operation):
    try:
        yield
    except (OSError, subprocess.SubprocessError) as error:
        warn(f"{operation}: {error}")


def snapshot(out, phase, marker=""):
    with best_effort(f"write {phase} snapshot"), (out / f"{phase}.txt").open("w") as log:
        print(marker, file=log, flush=True)
        for command in (
            GUEST_MEMORY,
            "dumpsys meminfo -s --local app.avoska",
            "dumpsys meminfo --oom",
        ):
            print(f"\n$ {command}", file=log, flush=True)
            with best_effort(f"{phase}: adb shell {command}"):
                subprocess.run(
                    ["adb", "shell", command], stdout=log, stderr=subprocess.STDOUT,
                    timeout=10, check=True,
                )


def observe(events, out, workload):
    remaining = PHASES.copy()
    pending = b""
    while remaining:
        exited = workload.poll() is not None
        # A log write may end mid-line. Copy only complete records into snapshots.
        *lines, pending = (pending + events.read()).split(b"\n")
        for line in lines:
            for phase, marker in remaining.items():
                if marker in line:
                    break
            else:
                continue
            del remaining[phase]
            snapshot(out, phase, line.decode(errors="replace").rstrip())

        # Drain once the workload has exited, including records emitted while a snapshot ran.
        if exited:
            break
        time.sleep(0.25)


def stop_sampler(sampler):
    with best_effort("stop /proc/meminfo sampler"):
        status = sampler.poll()
        if status is not None:
            warn(f"/proc/meminfo sampler exited early with status {status}")
            return
        sampler.terminate()
        try:
            sampler.wait(timeout=5)
        except subprocess.TimeoutExpired:
            sampler.kill()
            sampler.wait()


def run(capture, out, command):
    with ExitStack() as cleanup:
        events = None
        with best_effort("open boot log"):
            # The emulator keeps writing to this file even when the harness clears device logcat.
            events = cleanup.enter_context(capture.open("rb"))
            events.seek(0, 2)
        with best_effort("start /proc/meminfo sampler"):
            out.mkdir(parents=True, exist_ok=True)
            with (out / "proc-meminfo.txt").open("w") as log:
                sampler = subprocess.Popen(
                    ["adb", "shell", f"while true; do {GUEST_MEMORY}; sleep 0.5; done"],
                    stdout=log, stderr=subprocess.STDOUT,
                )
                cleanup.callback(stop_sampler, sampler)
        snapshot(out, "before-test")
        with subprocess.Popen(command) as workload:
            if events is not None:
                with best_effort("read boot log"):
                    observe(events, out, workload)
            status = workload.wait()
    return status if status >= 0 else 128 - status


def record_kills(attempt_root, output_root):
    for number in (1, 2):
        capture = attempt_root / f"emulator-{number}" / "boot-logcat.txt"
        with best_effort(f"extract kills from attempt {number}"):
            if not capture.is_file():
                continue
            out = output_root / f"attempt-{number}"
            out.mkdir(parents=True, exist_ok=True)
            with capture.open(errors="replace") as events, (out / "lmkd-kills.txt").open("w") as log:
                log.writelines(line for line in events if KILL.search(line))


if __name__ == "__main__":
    if sys.argv[1] == "--record-kills":
        record_kills(Path(sys.argv[2]), Path(sys.argv[3]))
    else:
        capture_path, output_path, *workload_command = sys.argv[1:]
        sys.exit(run(Path(capture_path), Path(output_path), workload_command))
