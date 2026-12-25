"""Measures the app with a folder of many files on one emulator. Started by dev/large-folders.sh; see
docs/ci.md, "Large folders". It judges nothing: a crash of the app is a result, not a failure.

  python3 dev/large-folders/measure.py --files N --download M --apk APK --peer PEER_BINARY --out DIR

The phone pairs with a stock Syncthing on the host (dev/resilience/peer.py), which holds N files. The
phases, each repeated where it can be: start without a folder, first exchange of the index, start with
the index, one folder read in steps, a selection, a download of M small files, start with their
catalogue, leaving the app, a kill in the middle of a download. Results: result.json (every reading), summary.md.
"""

import argparse
import json
import os
from pathlib import Path
import random
import re
import statistics
import sys
import time
import traceback
from types import SimpleNamespace
import urllib.parse

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "resilience"))

import device  # noqa: E402
import run as resilience  # noqa: E402
from device import PKG, shell  # noqa: E402

FOLDER = resilience.FOLDER
SMALL = "Notes"  # the directory that the download phase selects
MB = 1024 * 1024
STARTS = 5
READS = 5
QUIET = 6  # seconds in which the app brings no folder up to date that end a phase
MAX_CRASHES = 3  # in one phase, or in one start


def names(count, small):
    """`count` file paths, laid out as a shared home directory: photos by month in directories of up to 400,
    albums of 12, nested projects, and `small` notes in directories of 10. (path, size)"""
    pick = random.Random(count)
    out = [(f"{SMALL}/{n // 100:03} Archive/{n // 10:04}/Note {n:05} meeting summary.md", 2048) for n in range(small)]
    left = count - small
    photos, music = left * 6 // 10, left * 15 // 100
    for n in range(photos):
        album, item = divmod(n, 400)
        year, month = 2005 + album // 12 % 20, album % 12 + 1
        part = f" part {album // 240 + 1}" if album >= 240 else ""
        out.append((f"Photos/{year}/{year}-{month:02} Camera roll{part}/IMG_{year}{month:02}{item % 28 + 1:02}_{100000 + n % 800000}_{item:04}.jpg",
                    pick.randrange(1, 6) * MB))
    for n in range(music):
        album, item = divmod(n, 12)
        out.append((f"Music/Artist {album // 5:04}/Album {album:05} (Remastered)/{item + 1:02} - Track number {n:06}.flac", 128 * 1024))
    for n in range(left - photos - music):
        part, item = divmod(n, 10)
        out.append((f"Projects/client-{part // 200:03}/repository-{part // 20:04}/src/main/module{part % 20:02}/component_{n:06}_{item}.kt",
                    pick.randrange(500, 20_000)))
    return out


def fixture(count, small):
    def build(folder):
        made = set()
        for n, (path, size) in enumerate(names(count, small)):
            target = folder / path
            if target.parent not in made:
                target.parent.mkdir(parents=True, exist_ok=True)
                made.add(target.parent)
            # Unique at the start and sparse after it: the index has every block, the disk one page.
            with open(target, "wb") as f:
                f.write(f"{n} {path}\n".encode())
                f.truncate(size)
        return None
    return build


def spread(values):
    values = [v for v in values if v is not None]
    if not values:
        return "-"
    if len(values) == 1:
        return f"{values[0]:,.0f}"
    return f"{statistics.median(values):,.0f} ({min(values):,.0f} to {max(values):,.0f}, n={len(values)})"


class Measurement:
    def __init__(self, args):
        self.args = args
        # The peer of the "large" profile sends at 24 MiB/s instead of the suite's throttled rate.
        self.run = resilience.Run(SimpleNamespace(
            out=args.out, seed=1, rounds=1, trace=None, profile="large", peer=args.peer, apk=args.apk,
            bind_ip=args.bind_ip, host_ip=args.host_ip))
        self.run.w.scale = 4
        self.result = {"files": args.files, "download": args.download, "ram": args.ram, "crashes": [], "phases": {}}

    def log(self, text):
        self.run.log(f"{time.monotonic() - self.run.t0:7.1f} {text}")

    def save(self):
        with open(os.path.join(self.args.out, "result.json"), "w", encoding="utf-8") as f:
            json.dump(self.result, f, indent=1)

    # ------------------------------------------------------------------ readings
    @staticmethod
    def ask(path, timeout=60):
        out = shell(f"content read --uri '{device.PROBE}/{path}'", timeout=timeout)
        try:
            answer = json.loads(out or "")
        except ValueError:
            return None
        return answer if isinstance(answer, dict) else None

    def snapshot(self, reset=False):
        return self.ask(f"measure?reset={int(reset)}")

    def database(self):
        """{file: bytes} of Syncthing's database."""
        out = shell(device.app_shell("cd files/syncthing && find . -type f -path '*index*' -exec stat -c '%s %n' {} +"))
        return {name: int(size) for size, name in (line.split(" ", 1) for line in (out or "").splitlines() if " " in line)}

    def meminfo(self):
        out = shell(f"dumpsys meminfo {PKG}") or ""
        return {key: int(m[1]) * 1024 for key, label in (
            ("pss", "TOTAL PSS"), ("java", "Java Heap"), ("native", "Native Heap"), ("private_other", "Private Other"))
            if (m := re.search(rf"{label}:\s+(\d+)", out))}

    def crash(self, phase):
        """Records a crash of the app; its reason is in the crash log."""
        text = shell("logcat -b crash -d -t 400") or ""
        reasons = [line.split(": ", 1)[-1].strip() for line in text.splitlines()
                   if re.search(r"OutOfMemoryError|FATAL EXCEPTION|Fatal signal|fatal error|lowmemorykiller", line)]
        frames = [line.split("at ", 1)[-1].strip() for line in text.splitlines() if "at app.avoska." in line]
        exits = shell(f"dumpsys activity exit-info {PKG}") or ""
        reason = re.search(r"reason=\d+ \(([^)]*)\)[^\n]*", exits)
        entry = {"phase": phase, "at": round(time.monotonic() - self.run.t0, 1), "exit": reason[0][:300] if reason else None,
                 "log": reasons[-3:], "in": frames[-6:]}
        self.result["crashes"].append(entry)
        self.log(f"the app ended in {phase}: {entry['exit']}; {reasons[-2:]}")
        self.save()
        return entry

    # ------------------------------------------------------------------ actions
    def open(self):
        """A cold start: (Android's time to the first frame in ms, process ID)."""
        shell("input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard")
        out = shell(f"am start -W -n {PKG}/.MainActivity", timeout=180) or ""
        total = re.search(r"TotalTime: (\d+)", out)
        return (int(total[1]) if total else None), device.pid()

    def stop_app(self):
        shell(f"am force-stop {PKG}")
        for _ in range(60):
            if device.pid() == "":
                break
            time.sleep(0.5)
        time.sleep(2)

    def follow(self, phase, limit, done, every=2):
        """Reads the app every `every` seconds until done(snapshot) or `limit`. A crash opens the app again.
        Returns the last reading, those before each crash, and how it ended."""
        start, last, crashed, seen = time.monotonic(), None, [], device.pid()

        def result(end):
            return {"last": last, "crashed": crashed, "end": end, "seconds": round(time.monotonic() - start, 1)}
        while time.monotonic() - start < limit:
            # The process first: reading a dead app's probe starts a process without a screen.
            pid = device.pid()
            seen = seen or pid
            if pid is not None and pid != seen:
                crashed.append(last)
                self.crash(phase)
                last = None
                if len(crashed) >= MAX_CRASHES:
                    return result("crashed")
                self.stop_app()
                _, seen = self.open()
                continue
            snapshot = self.snapshot()
            if snapshot and snapshot.get("on") and str(snapshot["pid"]) == str(seen):
                last = snapshot
                if done(snapshot):
                    return result("done")
            time.sleep(every)
        return result("time limit")

    @staticmethod
    def quiet(snapshot):
        ends = [r["end"] for r in snapshot["reads"] + snapshot["passes"]]
        return bool(ends) and not snapshot["reading"] and snapshot["at"] - max(ends) > QUIET * 1000

    @staticmethod
    def engine_start():
        """How long the app's last start of Syncthing took, in ms: the bridge's call, until every folder can be read."""
        found = re.findall(r"Syncthing started: .* (\d+) ms", shell("logcat -d -s AvoskaEngine:I") or "")
        return int(found[-1]) if found else None

    # ------------------------------------------------------------------ phases
    def starts(self, name, entries, count=STARTS):
        """Cold starts, each until the list is complete and no read follows for a while."""
        found = []
        for n in range(count):
            self.stop_app()
            total, _ = self.open()
            if entries:
                ended = self.follow(name, 900, lambda s: self.quiet(s) and s["reads"] and s["reads"][-1]["entries"] >= entries)
            else:
                time.sleep(8)
                ended = {"last": self.snapshot(), "crashed": [], "end": "done"}
            snapshot = ended["last"]
            shown = [e["at"] for e in snapshot["lists"] if e["rows"] >= self.roots] if snapshot and entries else []
            found.append({"first_frame": total, "shown": shown[0] if shown else None, "end": ended["end"], "engine": self.engine_start(),
                          "crashed": ended["crashed"], "snapshot": snapshot})
            self.log(f"{name} {n + 1}: first frame {total} ms, engine {found[-1]['engine']} ms, list {shown[:1]} ms, {ended['end']}, "
                     f"reads {[r['end'] - r['start'] for r in snapshot['reads']] if snapshot else None}, "
                     f"stalls {sorted((s['ms'] for s in snapshot['stalls']), reverse=True)[:3] if snapshot else None}")
            if ended["end"] == "crashed":
                break
        self.result["phases"][name] = found
        self.save()

    def exchange(self):
        run, peer = self.run, self.run.peer
        status = peer.status(FOLDER) or {}
        sequence = status.get("sequence")
        quoted = urllib.parse.quote(FOLDER)
        seen = {"at": None, "poll": 0.0}
        start = time.monotonic()

        def complete(snapshot):
            now = time.monotonic()
            if seen["at"] is None and now - seen["poll"] > 5:
                seen["poll"] = now
                phone, _ = device.phone_json(f"/rest/db/status?folder={quoted}")
                got = (phone or {}).get("remoteSequence", {}).get(peer.device_id, -1)
                if got >= sequence:
                    seen["at"] = round(now - start, 1)
                    self.log(f"the phone has the index after {seen['at']} s")
            return seen["at"] is not None and self.quiet(snapshot) and snapshot["reads"] and snapshot["reads"][-1]["entries"] >= self.args.files
        ended = self.follow("exchange", self.args.exchange_limit, complete)
        ended["index_seconds"] = seen["at"]
        ended["database"] = self.database()
        ended["meminfo"] = self.meminfo()
        self.result["phases"]["exchange"] = ended
        self.save()
        self.log(f"exchange: {ended['end']} after {ended['seconds']} s, {len(ended['crashed'])} crashes, "
                 f"{len(ended['last']['reads']) if ended['last'] else None} reads, database {sum(ended['database'].values()) / MB:.0f} MiB")

    def reads(self):
        quoted = urllib.parse.quote(FOLDER)
        for name, live, count in (("read", 0, READS), ("live", 1, 2)):
            found = []
            for _ in range(count):
                answer = self.ask(f"read?folder={quoted}&live={live}", timeout=400)
                if answer is None and device.pid() == "":
                    self.crash(name)
                    self.open()
                    self.follow(name, 300, self.quiet)
                found.append(answer)
                self.log(f"{name}: {answer}")
            self.result["phases"][name] = found
        self.save()

    def toggles(self):
        """Turning one file on, until the folder is up to date."""
        found = []
        for path, _ in names(self.args.files, self.args.download)[-3:]:
            self.snapshot(reset=True)
            start = time.monotonic()
            ok, detail = self.run.command("select", folder=FOLDER, path=path)
            ended = self.follow("toggle", 200, self.quiet, every=1)
            found.append({"ok": ok, "detail": detail, "command": round(time.monotonic() - start - ended["seconds"], 2), "snapshot": ended["last"]})
            # Off again, so the download below holds only the small files.
            self.run.command("deselect", folder=FOLDER, path=path)
            self.follow("toggle", 200, self.quiet, every=1)
        self.result["phases"]["toggle"] = found
        self.log(f"toggles: reads {[len(t['snapshot']['reads']) if t['snapshot'] else None for t in found]}")
        self.save()

    def download(self):
        before = self.snapshot(reset=True)
        published = (device.probe_snapshot(device.PROBE_STATE) or {}).get("downloads", {}).get("published", 0)
        # An automatic run may take the selection before the Sync: the files count from here.
        ok, detail = self.run.command("select", folder=FOLDER, path=SMALL)
        started = self.run.command("sync")
        start = time.monotonic()
        progress = []

        def fetched(snapshot):
            probe = device.probe_snapshot(device.PROBE_STATE) or {}
            done = probe.get("downloads", {}).get("published", 0) - published
            progress.append((round(time.monotonic() - start, 1), done))
            return probe.get("transfer", {}).get("phase") == "IDLE" and done >= self.args.download and self.quiet(snapshot)
        ended = self.follow("download", self.args.download_limit, fetched, every=3)
        ended.update(select=[ok, detail], sync=started, before=before, progress=progress, meminfo=self.meminfo())
        self.result["phases"]["download"] = ended
        self.save()
        last = ended["last"]
        self.log(f"download: {ended['end']}, {progress[-1:]} files, reads {len(last['reads']) if last else None}, "
                 f"writes {len(last['writes']) if last else None}, {sum(w['bytes'] for w in last['writes']) / MB if last else 0:.0f} MiB")

    def leaves(self):
        """Leaving the app: Home, until Syncthing has stopped."""
        found = []
        for _ in range(3):
            before = (device.probe_snapshot(device.PROBE_STATE) or {}).get("engine", {}).get("stops")
            self.snapshot(reset=True)
            start = time.monotonic()
            shell("input keyevent KEYCODE_HOME")
            stopped = None
            while time.monotonic() - start < 120:
                now = (device.probe_snapshot(device.PROBE_STATE) or {}).get("engine", {}).get("stops")
                if now is not None and before is not None and now > before:
                    stopped = round(time.monotonic() - start, 1)
                    break
                time.sleep(0.5)
            found.append({"seconds": stopped, "snapshot": self.snapshot(), "database": self.database()})
            self.open()
            self.follow("leave", 300, self.quiet)
        self.result["phases"]["leave"] = found
        self.log(f"leaving: {[f['seconds'] for f in found]} s")
        self.save()

    def library(self):
        """(files of the download in the library, their rows in the catalogue on disk)."""
        files = shell(device.app_shell("find files/library -name '*meeting summary.md' | wc -l"))
        rows = shell(device.app_shell("cat files/catalogue.json files/catalogue-added.jsonl 2>/dev/null | grep -o 'meeting summary.md' | wc -l"))
        return int((files or "0").strip() or 0), int((rows or "0").strip() or 0)

    def kill(self):
        """A kill in the middle of a download: files finished without a row in the catalogue are found
        again by the next run, without a new download."""
        run, count = self.run, self.args.download
        run.command("deselect", folder=FOLDER, path=SMALL)
        run.wait(300, "the first download is removed", lambda: (self.library()[0] == 0, "files left"))
        run.command("select", folder=FOLDER, path=SMALL)
        run.command("sync")
        run.wait(600, "half of the files are there again", lambda: (self.library()[0] >= count // 2, "fewer files"))
        self.stop_app()
        files, rows = self.library()
        self.open()
        run.command("sync")

        def finished(snapshot):
            idle = (device.probe_snapshot(device.PROBE_STATE) or {}).get("transfer", {}).get("phase") == "IDLE"
            return idle and self.quiet(snapshot) and self.library()[1] >= count
        ended = self.follow("kill", self.args.download_limit, finished, every=3)
        last = ended["last"] or {}
        self.result["phases"]["kill"] = {
            "files": files, "rows": rows, "end": ended["end"], "after": self.library(),
            "recorded": last.get("published"), "unfetched": last.get("publishedUnfetched")}
        self.log(f"kill: {self.result['phases']['kill']}")
        self.save()

    def maintenance(self):
        """Temporary: the weekly maintenance falls due, with a tenth of the files changed, and more change during it."""
        run, peer, args = self.run, self.run.peer, self.args
        quoted = urllib.parse.quote(FOLDER)
        main = f"/data/data/{PKG}/files/syncthing/index-v2/main.db"

        def last():
            return (shell(f"sqlite3 {main} \"SELECT hex(value) FROM kv WHERE key = 'dbsvc/lastMaint'\" 2>&1") or "").strip()

        def published():
            return (device.probe_snapshot(device.PROBE_STATE) or {}).get("downloads", {}).get("published")

        def change(picked, mark):
            for path, size in picked:
                with open(os.path.join(peer.folder, path), "wb") as f:
                    f.write(f"{mark} {path}\n".encode())
                    f.truncate(size)
            assert peer.rest("POST", f"/rest/db/scan?folder={quoted}", timeout=3600) is not None
        self.stop_app()
        device.adb("root")
        time.sleep(5)
        device.adb("wait-for-device")
        every = names(args.files, args.download)
        change(every[:20] + every[args.download::10], "first")
        self.log(f"maintenance: clock {shell('settings put global auto_time 0; date @$(($(date +%s) + 691200)); sync; echo 3 > /proc/sys/vm/drop_caches; whoami')}")
        self.open()
        start, base, before, changed, found = time.monotonic(), published(), last(), False, []
        self.log(f"maintenance: last {before}, published {base}")
        seen = device.pid()
        while time.monotonic() - start < 420:
            now = time.monotonic() - start
            if not changed and now > 63:
                changed = True
                change(every[20:40], "second")
                self.log(f"maintenance: second change after {time.monotonic() - start:.1f} s")
                with open(os.path.join(args.out, "during.png"), "wb") as f:
                    f.write(device.adb("exec-out", "screencap", "-p", binary=True)[1])
            wal = shell(f"stat -c %s /data/data/{PKG}/files/syncthing/index-v2/folder*-wal")
            phone, _ = device.phone_json(f"/rest/db/status?folder={quoted}")
            found.append([round(now, 1), last()[-24:], published(), (phone or {}).get("remoteSequence", {}).get(peer.device_id),
                          (phone or {}).get("state"), (wal or "").strip(), device.pid()])
            self.log(f"maintenance: {found[-1]}")
            time.sleep(1)
        with open(os.path.join(args.out, "after.png"), "wb") as f:
            f.write(device.adb("exec-out", "screencap", "-p", binary=True)[1])
        snapshot = self.snapshot()
        self.log(f"maintenance: same process {device.pid() == seen}, peer sequence {(peer.status(FOLDER) or {}).get('sequence')}, "
                 f"ran {last() != before}, published {published()}, stalls {snapshot and snapshot['stalls']}")
        self.result["phases"]["maintenance"] = found
        self.save()

    def play(self):
        run, args = self.run, self.args
        self.roots = len({path.split("/")[0] for path, _ in names(args.files, args.download)})
        run.setup_device()
        run.setup_peer(fixture(args.files, args.download), args.files)
        # Measuring begins with a process that finds this file.
        run.device_command(device.app_shell("touch files/debug-measure"))
        self.stop_app()
        self.open()
        props = {p: (shell(f"getprop {p}") or "").strip() for p in (
            "dalvik.vm.heapgrowthlimit", "dalvik.vm.heapsize", "ro.config.low_ram", "ro.build.version.sdk")}
        self.result["device"] = {**props, "meminfo": (shell("head -3 /proc/meminfo") or "").split("\n"), "cpus": (shell("nproc") or "").strip()}
        self.log(f"device: {self.result['device']}")
        self.starts("start_empty", 0)
        run.pair()
        # The user sees Files while the first index comes in, as after setup.
        self.stop_app()
        self.open()
        self.exchange()
        if self.result["phases"]["exchange"]["index_seconds"] is None:
            return
        self.starts("start_index", args.files)
        if self.result["phases"]["start_index"][-1]["end"] != "done":
            return
        self.reads()
        self.toggles()
        self.download()
        self.leaves()
        self.maintenance()
        self.starts("start_catalogue", args.files)
        self.kill()

    # ------------------------------------------------------------------ summary
    def summary(self):
        r, phases = self.result, self.result["phases"]
        lines = [f"### {r['files']:,} files, {r['ram']} MiB of memory", "",
                 f"Device: {r.get('device', {})}", "", "| Measurement | Median (range) |", "|---|---|"]

        def row(name, value):
            lines.append(f"| {name} | {value} |")

        def of(snapshots, read):
            return spread([read(s) for s in snapshots if s])
        for name, label in (("start_empty", "without a folder"), ("start_index", "with the index"), ("start_catalogue", "with the index and the downloaded files")):
            found = phases.get(name) or []
            snapshots = [f["snapshot"] for f in found]
            row(f"Start {label}: crashes", f"{sum(len(f['crashed']) for f in found)} in {len(found)} starts")
            row(f"Start {label}: first frame, ms", spread([f["first_frame"] for f in found]))
            if name != "start_empty":
                row(f"Start {label}: list shown, ms", spread([f["shown"] for f in found]))
                row(f"Start {label}: reads", of(snapshots, lambda s: len(s["reads"])))
                row(f"Start {label}: one read, ms", spread([x["end"] - x["start"] for s in snapshots if s for x in s["reads"]]))
                row(f"Start {label}: start of Syncthing, ms", spread([f.get("engine") for f in found]))
            row(f"Start {label}: longest stall, ms", of(snapshots, lambda s: max([x["ms"] for x in s["stalls"]], default=0)))
            row(f"Start {label}: peak heap, MiB", of(snapshots, lambda s: s["heap"]["peak"] / MB))
        if exchange := phases.get("exchange"):
            all_of = [s for s in [*exchange["crashed"], exchange["last"]] if s]
            row("First exchange: end", f"{exchange['end']}, {len(exchange['crashed'])} crashes")
            row("First exchange: index complete, s", exchange["index_seconds"])
            row("First exchange: until quiet, s", exchange["seconds"])
            row("First exchange: reads", sum(len(s["reads"]) for s in all_of))
            busy = sum(x["end"] - x["start"] for s in all_of for x in s["reads"] + s["passes"])
            row("First exchange: time bringing the folder up to date", f"{busy / 10 / exchange['seconds']:.0f}%")
            row("First exchange: longest stall, ms", max([x["ms"] for s in all_of for x in s["stalls"]], default=0))
            row("First exchange: peak heap, MiB", f"{max([s['heap']['peak'] for s in all_of], default=0) / MB:.0f} of {max([s['heap']['max'] for s in all_of], default=0) / MB:.0f}")
            row("First exchange: database, MiB", f"{sum(exchange['database'].values()) / MB:.0f}")
        for step in ("bridge", "pages", "names", "unchanged"):
            row(f"One read, {step}, ms", spread([f.get(step) for f in phases.get("read") or [] if f]))
        if toggled := [t["snapshot"] for t in phases.get("toggle") or []]:
            row("A selection: reads", of(toggled, lambda s: len(s["reads"])))
            row("A selection: up to date after, ms", of(toggled, lambda s: max((x["end"] for x in s["reads"] + s["passes"]), default=0) -
                                                        min((x["start"] for x in s["reads"] + s["passes"]), default=0)))
        for step in ("bridge", "pages", "names", "unchanged"):
            row(f"One read, heap kept by {step}, MiB", spread([f[step] / MB for f in phases.get("live") or [] if f and step in f]))
        if download := phases.get("download"):
            last = download["last"]
            row("Download: end", f"{download['end']}, {len(download['crashed'])} crashes, {download['progress'][-1:]}")
            if last:
                row("Download: reads", len(last["reads"]))
                row("Download: one read, ms", spread([x["end"] - x["start"] for x in last["reads"]]))
                row("Download: catalogue writes", len(last["writes"]))
                row("Download: catalogue bytes, MiB", f"{sum(w['bytes'] for w in last['writes']) / MB:.1f}")
                row("Download: one catalogue write, ms", spread([w["ms"] for w in last["writes"]]))
                row("Download: longest stall, ms", max([x["ms"] for x in last["stalls"]], default=0))
                fetched = [at for at, done in download["progress"] if done >= r["download"]]
                row(f"Download: {r['download']:,} files, s", fetched[0] if fetched else None)
                row("Download: written by the app, MiB", f"{(last['process'].get('write_bytes', 0) - (download['before'] or last)['process'].get('write_bytes', 0)) / MB:.0f}")
                row("Download: CPU, s", f"{(last['cpu'] - (download['before'] or last)['cpu']) / 1000:.0f}")
        if leave := phases.get("leave"):
            row("Leaving: Syncthing stopped, s", spread([f["seconds"] for f in leave]))
        if kill := phases.get("kill"):
            row("Kill in a download: files on the phone, rows on disk", f"{kill['files']:,}, {kill['rows']:,}")
            row("Kill in a download: recorded by the next run, without a fetch", f"{kill['recorded']}, {kill['unfetched']} ({kill['end']})")
        lines += ["", f"Crashes: {json.dumps(r['crashes'], ensure_ascii=False)}", ""]
        return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--files", type=int, required=True)
    parser.add_argument("--download", type=int, default=2000, help="how many of the files are small ones to download")
    parser.add_argument("--ram", default="?", help="the emulator's memory in MiB, for the report")
    parser.add_argument("--apk", required=True)
    parser.add_argument("--peer", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--host-ip", default="10.0.2.2")
    parser.add_argument("--bind-ip", default="127.0.0.1")
    parser.add_argument("--exchange-limit", type=int, default=3600)
    parser.add_argument("--download-limit", type=int, default=1200)
    args = parser.parse_args()
    if not 0 < args.download < args.files:
        parser.error("--download must be above 0 and below --files")
    os.makedirs(args.out, exist_ok=True)
    measurement = Measurement(args)
    code = 0
    try:
        measurement.play()
    except Exception:  # noqa: BLE001 - what was measured before is kept
        measurement.result["error"] = traceback.format_exc()
        measurement.log(measurement.result["error"])
        code = 1
    finally:
        measurement.save()
        try:
            text = measurement.summary()
        except Exception:  # noqa: BLE001
            text, code = traceback.format_exc(), 1
        with open(os.path.join(args.out, "summary.md"), "w", encoding="utf-8") as f:
            f.write(text)
        print(text)
        measurement.run.logcat.stop()
        measurement.run.peer.stop()
    return code


if __name__ == "__main__":
    sys.exit(main())
