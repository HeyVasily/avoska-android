#!/usr/bin/env python3
"""Collect guest memory diagnostics while an emulator workload runs."""

from contextlib import ExitStack, contextmanager
import os
import re
from shutil import copyfile
import subprocess
import sys
import time
from pathlib import Path


GUEST_MEMORY = "date '+%m-%d %H:%M:%S.%N'; cat /proc/meminfo"
PHASES = {
    "syncthing-start": b"AvoskaEngine: Syncthing started:",
    "download-1": b"AvoskaEngine: Download published,",
    "download-2": b"AvoskaEngine: Download published,",
}
BACKGROUND_MARK = b"AvoskaE2E: before the background completion"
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


def installed_package():
    with best_effort("query pm path app.avoska"):
        result = subprocess.run(
            ["adb", "shell", "pm", "path", "app.avoska"],
            capture_output=True, text=True, timeout=2,
        )
        # Package Manager returns 1 with no output until the package is present.
        if result.returncode == 1 and not (result.stdout or result.stderr):
            return None
        result.check_returncode()
        return next((line for line in result.stdout.splitlines() if line.startswith("package:")), None)


def observe(events, out, workload, refresh_sampler=None):
    remaining = PHASES.copy() if events is not None else {}
    if events is not None and os.environ.get("AVOSKA_ADB_TRANSPORT_IMAGE"):
        remaining["adb-transport-checkpoint"] = BACKGROUND_MARK
    pending = b""
    next_probe = 0.0
    while remaining or next_probe is not None or refresh_sampler is not None:
        exited = workload.poll() is not None
        if not exited and refresh_sampler is not None:
            refresh_sampler()
        if next_probe is not None and (exited or time.monotonic() >= next_probe):
            package_path = installed_package()
            if package_path:
                snapshot(out, "installed", f"pm path app.avoska: {package_path}")
                next_probe = None
            else:
                next_probe = time.monotonic() + 1
        # A log write may end mid-line. Copy only complete records into snapshots.
        chunk = events.read() if remaining else b""
        *lines, pending = (pending + chunk).split(b"\n")
        for line in lines:
            for phase, marker in remaining.items():
                if marker in line:
                    break
            else:
                continue
            del remaining[phase]
            if phase == "adb-transport-checkpoint":
                with best_effort("capture ADB transport at background checkpoint"):
                    subprocess.run(
                        ["bash", Path(__file__).with_name("emulator-attempts.sh"),
                         "capture-adb-transport", out / f"{phase}.txt"],
                        timeout=45, check=True,
                    )
            else:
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


def start_sampler(log, wait_for_device=False):
    adb = ["adb", "wait-for-device"] if wait_for_device else ["adb"]
    return subprocess.Popen(
        adb + ["shell", f"while true; do {GUEST_MEMORY}; sleep 0.5; done"],
        stdout=log, stderr=subprocess.STDOUT,
    )


def run(capture, out, command, reboot=False):
    with ExitStack() as cleanup:
        events = None
        with best_effort("open boot log"):
            # The emulator keeps writing to this file even when the harness clears device logcat.
            events = cleanup.enter_context(capture.open("rb"))
            events.seek(0, 2)
        sampler = None
        with best_effort("start /proc/meminfo sampler"):
            out.mkdir(parents=True, exist_ok=True)
            log = cleanup.enter_context((out / "proc-meminfo.txt").open("w"))
            sampler = start_sampler(log)
            cleanup.callback(lambda: stop_sampler(sampler))

        restarted = False

        def reconnect_sampler():
            nonlocal restarted, sampler
            if restarted or sampler.poll() is None:
                return
            restarted = True
            with best_effort("reconnect /proc/meminfo sampler after guest reboot"):
                print(f"Sampler disconnected with status {sampler.returncode}, waiting for device", file=log, flush=True)
                sampler = start_sampler(log, wait_for_device=True)

        snapshot(out, "before-test")
        with subprocess.Popen(command) as workload:
            with best_effort("read boot log"):
                observe(events, out, workload, reconnect_sampler if reboot and sampler is not None else None)
            status = workload.wait()
    return status if status >= 0 else 128 - status


def collect_attempt_logs(attempt_root, output_root):
    for number in (1, 2):
        attempt = attempt_root / f"emulator-{number}"
        out = output_root / f"attempt-{number}"
        for name in ("adb-server.log", "emulator.log"):
            source = attempt / name
            with best_effort(f"copy {name} from attempt {number}"):
                # The workflows pre-create the emulator log even if the attempt is skipped.
                if source.is_file() and source.stat().st_size:
                    out.mkdir(parents=True, exist_ok=True)
                    copyfile(source, out / name)

        capture = attempt / "boot-logcat.txt"
        with best_effort(f"extract kills from attempt {number}"):
            if not capture.is_file():
                continue
            out.mkdir(parents=True, exist_ok=True)
            with capture.open(errors="replace") as events, (out / "lmkd-kills.txt").open("w") as log:
                log.writelines(line for line in events if KILL.search(line))


if __name__ == "__main__":
    if sys.argv[1] == "--collect-attempt-logs":
        collect_attempt_logs(Path(sys.argv[2]), Path(sys.argv[3]))
    else:
        reboot = sys.argv[1] == "--guest-reboot"
        capture_path, output_path, *workload_command = sys.argv[2 if reboot else 1:]
        sys.exit(run(Path(capture_path), Path(output_path), workload_command, reboot=reboot))
