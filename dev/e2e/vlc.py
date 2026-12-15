"""Playback with a real video player and the app's content provider."""

import base64
import re
import time

from dev.e2e.device import DEV, PKG, Failure, negate, waits

VLC = "org.videolan.vlc"
CLIP = "Colour clip.avi"
CLIP_PATH = f"Clips/{CLIP}"


class Playback:
    def __init__(self, scenario):
        self.scenario = scenario
        self.ui = scenario.ui
        self.device = scenario.device
        self.wait = scenario.wait
        self.log = scenario.log
        self.check = scenario.check
        self.raw = scenario.out / "frame.raw"
        self.frame_from = self.frame_at = self.frame = -1
        self.font_cache = ""

    def colour(self, mode):
        if self.device.capture(self.raw, png=False) is None:
            return None
        status, result = waits.run(["python3", "-I", str(DEV / "e2e-clip.py"), mode, str(self.raw)], timeout=15)
        try:
            return int(result) if status == 0 else None
        except ValueError:
            return None

    def frame_index(self):
        self.frame_from = time.monotonic()
        index = self.colour("index")
        self.frame_at = time.monotonic()
        if index is None:
            return None
        self.frame = index
        return index >= 0

    def seeked_past(self, colour, start):
        answer = self.frame_index()
        if answer is not True:
            return answer
        # A ten-second colour can change once immediately, then once per full ten seconds.
        return self.frame >= colour + 2 + int((self.frame_at - start) // 10)

    def vlc_playing(self):
        top = self.device.top_activity()
        if top is None or self.device.clear_focus() is None:
            return None
        if re.search(r"ResolverActivity|ChooserActivity|intentresolver", top):
            self.log("VLC: the system asked which app opens the clip")
            self.ui.tap("VLC")
            if self.ui.has("Just once"):
                self.ui.tap("Just once")
            return False
        if f"{VLC}/" not in top:
            return False
        activities = self.device.dump("dumpsys activity activities")
        return None if activities is None else f"dat=content://{PKG}.files/" in activities

    def download_clip(self):
        before = self.scenario.cursor()["downloads"]["published"]
        self.wait(20, "the video is absent before the first tap", negate(self.device.library_has), CLIP)
        self.open_clip()
        self.scenario.wait_probe(30, "the clip tap publishes the AVI",
                                 lambda d: d["downloads"]["published"] == before + 1 and d["downloads"]["last"] == CLIP_PATH)

    def open_clip(self, *, choose_app=False):
        if choose_app:
            self.ui.tap(f"More actions for {CLIP}")
            self.wait(15, "Open with in the video menu", self.ui.has, "Open with")
            self.scenario.transfer_screenshot("open-with-menu")
            self.ui.tap("Open with")
            self.wait(20, "Open with displays the Android chooser", self.chooser_on_top)
        else:
            self.open_through_player(CLIP)
        self.wait(120, "VLC opens the clip from a content URI", self.vlc_playing)

    def open_through_player(self, name):
        """Taps a video that Media3 cannot decode; the built-in player offers the other apps."""
        self.ui.tap(name)
        self.wait(120, "the built-in player offers Open with", self.player_offers_apps)
        self.scenario.transfer_screenshot("player-open-with")
        self.ui.tap("Open with")
        self.wait(20, "Open with displays the Android chooser", self.chooser_on_top)

    def player_offers_apps(self):
        top = self.device.top_activity()
        if top is None:
            return None
        return "PlayerActivity" in top and self.ui.has("Open with")

    def chooser_on_top(self):
        top = self.device.top_activity()
        return None if top is None else "ChooserActivity" in top

    def tips_or_frame(self):
        if self.ui.query(lambda: any(t in self.ui.texts for t in ("Close", "Video player tips", "Got it"))):
            return True
        return self.frame_index()

    def dismiss_screen(self):
        if self.ui.dump() is None:
            return None
        for text in ("Got it", "Close", "Next"):
            node = self.ui.named(text)
            if node is not None:
                self.ui.tap_node(node)
                self.log(f"VLC: answered {text!r} on a first-run screen")
                return False
        return True

    def session_playing(self):
        dump = self.device.dump("dumpsys media_session")
        if dump is None:
            return None
        (self.scenario.out / "media-session.txt").write_text(dump)
        is_vlc = False
        for line in dump.splitlines():
            if "package=" in line:
                is_vlc = line.strip().split()[0] == f"package={VLC}"
            if is_vlc and "state=PlaybackState {state=PLAYING(3)" in line:
                return True
        return False

    def dismiss_first_run(self):
        self.wait(30, "VLC shows the clip or its first-run tips", self.tips_or_frame)
        self.wait(30, "VLC's first-run screens are answered", self.dismiss_screen)
        ok, last = self.scenario.waits.until(30, "VLC plays the clip", self.session_playing)
        if not ok:
            self.ui.dump()
            raw = self.scenario.out / "ui.xml"
            if raw.exists():
                (self.scenario.out / "vlc-first-run-ui.xml").write_bytes(raw.read_bytes())
            raise Failure(f"VLC did not start playing after its first-run screens: {last}")
        self.wait(20, "a colour of the clip on screen", self.frame_index)

    def subtitle_pixels(self):
        samples = []

        def observe():
            pixels = self.colour("subtitle")
            if pixels is None:
                return None
            samples.append(pixels)
            return len(samples) >= 8

        self.scenario.waits.until(30, "8 samples of the subtitle area", observe)
        return max(samples, default=0)

    def cache_walk(self):
        # The userdebug image provides root to walk VLC's private cache one directory at a time.
        script = f'''
exec 2>&1
[ "$(id -u)" = 0 ] || {{ echo "AVOSKA-DENIED no root"; exit 0; }}
cd /data/data/{VLC} && ls -a >/dev/null || {{ echo "AVOSKA-DENIED /data/data/{VLC}"; exit 0; }}
for c in app_vlc .cache fontconfig; do
  names="$(ls -a)" || {{ echo "AVOSKA-DENIED $PWD"; exit 0; }}
  printf '%s\\n' "$names" | grep -qxF "$c" || {{ echo "AVOSKA-ABSENT $PWD/$c"; exit 0; }}
  cd "$c" && ls -a >/dev/null || {{ echo "AVOSKA-DENIED $PWD"; exit 0; }}
done
ls -l && echo AVOSKA-LISTED || echo "AVOSKA-DENIED $PWD"
'''
        encoded = base64.b64encode(script.encode()).decode()
        return self.device.read(f"echo {encoded} | base64 -d | su 0 sh")

    def font_cache_built(self):
        out = self.cache_walk()
        if out is None:
            return None
        if "AVOSKA-DENIED" in out:
            raise Failure(f"could not read VLC's font cache directory: {out}")
        if out.endswith("AVOSKA-LISTED"):
            self.font_cache = "\n".join(
                line for line in out.splitlines() if re.search(r"\.cache-[0-9]+$", line)
            )
            return bool(self.font_cache)
        return False if "AVOSKA-ABSENT" in out else None

    def prepare(self, apk):
        ui, device = self.ui, self.device
        device.require("install", "-r", apk, timeout=300)
        device.adb("shell", "pm", "grant", VLC, "android.permission.POST_NOTIFICATIONS")
        package = device.read(f"dumpsys package {VLC}") or ""
        version = re.search(r"^\s*versionName=.*$", package, re.MULTILINE)
        self.log(f"VLC: {version[0].strip() if version else 'version unknown'}")
        cache = self.cache_walk()
        if not cache or "AVOSKA-DENIED" in cache:
            raise Failure("the VLC stage needs a root shell that lists VLC's private data")
        ui.act("am", "start", "-W", "-n", f"{VLC}/.StartActivity")
        self.wait(120, "VLC builds its font cache on its first start", self.font_cache_built)
        self.log(f"VLC: font cache {self.font_cache}")
        device.shell("am", "force-stop", VLC)

    def run(self, apk):
        ui, device = self.ui, self.device
        self.prepare(apk)

        self.wait(30, "Clips folder", ui.has, "Clips")
        ui.tap("Clips")
        self.wait(20, "Clips folder content", ui.has, CLIP)
        ui.tap_switch("Colour clip.srt")
        self.wait(25, "Sync available for the subtitles", ui.enabled, "Sync")
        ui.tap("Sync")
        self.wait(60, "subtitles on the device", device.library_has, "Colour clip.srt")
        self.wait(30, "the subtitle Sync has ended", negate(self.scenario.uidt_running))

        self.download_clip()
        self.check(f"tapping a video downloads it, and the player opens it in VLC through content://{PKG}.files")
        self.dismiss_first_run()
        ui.key("BACK")
        self.wait(20, "Back returns to Avoska", ui.avoska_on_top)

        self.open_clip(choose_app=True)
        self.wait(20, "a colour of the clip on screen", self.frame_index)
        initial, start = self.frame, self.frame_from
        self.scenario.transfer_screenshot("vlc-playing")
        self.check(f"VLC plays the clip (colour {initial})")
        for _ in range(4):
            ui.key("MEDIA_FAST_FORWARD")
        self.wait(8, "the screen shows a colour past playback", self.seeked_past, initial, start)
        self.scenario.transfer_screenshot("vlc-after-seek")
        session = device.read("dumpsys media_session") or ""
        if position := re.search(r"position=[0-9]+", session):
            self.log(f"VLC media session: {position[0]}")
        self.check(f"VLC seeks forward from colour {initial} to {self.frame} in {self.frame_at - start:.1f} s")
        clipdata = self.subtitle_pixels()
        self.scenario.transfer_screenshot("vlc-subtitles-clipdata")
        ui.key("BACK")
        self.wait(20, "Back returns to Avoska", ui.avoska_on_top)
        self.check("Back from VLC returns to Avoska")

        device.shell("run-as", PKG, "touch", "files/debug-subtitles-extra")
        self.open_clip(choose_app=True)
        self.wait(20, "a colour of the clip on screen", self.frame_index)
        extra = self.subtitle_pixels()
        self.scenario.transfer_screenshot("vlc-subtitles-extra")
        ui.key("BACK")
        device.shell("run-as", PKG, "rm", "files/debug-subtitles-extra")
        self.wait(20, "Back returns to Avoska", ui.avoska_on_top)
        self.log(f"SUBTITLES clip data: {clipdata} near-white pixels in the video's lower third")
        self.log(f"SUBTITLES subtitles_location extra: {extra} near-white pixels in the video's lower third")
