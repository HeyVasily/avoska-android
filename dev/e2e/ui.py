"""Fresh accessibility dumps and UI input with read-back."""

import re
import xml.etree.ElementTree as ET

from dev.e2e.device import Failure, PKG, negate


def center(node):
    x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", node.attrib["bounds"]))
    return (x1 + x2) // 2, (y1 + y2) // 2


class UI:
    def __init__(self, device, wait, log, read=None):
        self.device = device
        self.wait = wait
        self.log = log
        self.read = read or self.run_dump
        self.nodes = []
        self.parents = {}
        self.texts = []

    def run_dump(self):
        path = "/sdcard/ui.xml"
        result = self.device.read(f"uiautomator dump {path}")
        if result is None or f"dumped to: {path}" not in result:
            (self.device.out / "ui-dump-error.txt").write_text(result or "incomplete UI dump")
            return None
        return self.device.read(f"cat {path}")

    def dump(self):
        if self.device.clear_focus() is None:
            return None
        raw = self.read()
        try:
            root = ET.fromstring(raw)
            nodes = list(root.iter("node"))
            if root.tag != "hierarchy" or not nodes:
                return None
            for node in nodes:
                center(node)
        except (ET.ParseError, KeyError, TypeError, ValueError):
            return None
        self.nodes = nodes
        self.parents = {child: parent for parent in root.iter() for child in parent}
        self.texts = [node.get(k) for node in nodes for k in ("text", "content-desc") if node.get(k)]
        (self.device.out / "ui.xml").write_text(raw)
        (self.device.out / "ui-texts.txt").write_text("\n".join(self.texts) + "\n")
        return True if self.device.clear_focus() is not None else None

    def named(self, text):
        return next((n for n in self.nodes if text in (n.get("text"), n.get("content-desc"))), None)

    def field(self):
        return next((n for n in self.nodes if n.get("class") == "android.widget.EditText"), None)

    def switch(self, label):
        node = self.named(label)
        if node is None:
            return None
        y = center(node)[1]
        switches = (n for n in self.nodes if n.get("checkable") == "true")
        closest = min(switches, key=lambda n: abs(center(n)[1] - y), default=None)
        return closest if closest is not None and abs(center(closest)[1] - y) <= 120 else None

    def query(self, selector):
        if self.dump() is None:
            return None
        return selector()

    def has(self, text):
        return self.query(lambda: self.named(text) is not None)

    def enabled(self, text):
        def enabled():
            node = self.named(text)
            while node is not None:
                if node.get("enabled") == "false":
                    return False
                if node.get("clickable") == "true":
                    return node.get("enabled") == "true"
                node = self.parents.get(node)
            return False

        return self.query(enabled)

    def checked(self, text):
        def checked():
            node = self.switch(text)
            return None if node is None else node.get("checked") == "true"
        return self.query(checked)

    def tap_node(self, node):
        self.act("input", "tap", *map(str, center(node)))

    def tap(self, text):
        self.wait(15, f"element {text!r} on screen", self.has, text)
        self.tap_node(self.named(text))

    def tap_switch(self, text):
        self.wait(15, f"a switch next to {text!r}", self.query, lambda: self.switch(text) is not None)
        self.tap_node(self.switch(text))

    def scroll(self, direction, text):
        """Drags the page "down" or "up" by half a screen at a time, until its last or first row [text] shows."""
        def shown():
            seen = self.has(text)
            if seen is False:
                x, middle = center(self.nodes[0])
                start, end = middle * 3 // 2, middle // 2
                if direction == "up":
                    start, end = end, start
                self.act("input", "swipe", *map(str, (x, start, x, end, 300)))
            return seen

        self.wait(30, f"{text!r} after scrolling {direction}", shown)

    def key(self, key):
        self.act("input", "keyevent", f"KEYCODE_{key}")

    def act(self, *args):
        self.device.require_clear_screen()
        self.device.shell(*args)

    def focus(self):
        return self.device.clear_focus()

    def avoska_on_top(self):
        focus = self.focus()
        return None if focus is None else f" {PKG}/" in focus

    def shade_open(self):
        focus = self.focus()
        return None if focus is None else "NotificationShade" in focus

    def open_shade(self):
        self.act("cmd", "statusbar", "expand-notifications")
        self.wait(15, "the notification shade is open", self.shade_open)

    def ancestor(self, node, resource_id):
        while node is not None and node.get("resource-id") != resource_id:
            node = self.parents.get(node)
        return node

    def notification_row(self, title):
        return self.ancestor(self.named(title), "android:id/status_bar_latest_event_content")

    def expand_notification(self, title):
        """Opens the actions of a notification, on its own or in the app's group of them."""
        self.wait(20, f"notification {title!r}", self.has, title)
        if self.notification_row(title) is None:
            group = self.ancestor(self.named(title), "com.android.systemui:id/notification_children_container")
            if group is None:
                raise Failure(f"{title!r} is not a notification")
            self.tap_node(next(node for node in group.iter("node") if node.get("content-desc") == "Expand"))
            self.wait(15, f"the group shows {title!r} in its own row", self.query,
                      lambda: self.notification_row(title) is not None)
        row = self.notification_row(title)
        button = next((node for node in row.iter("node") if node.get("content-desc") == "Expand"), None)
        if button is not None:
            self.tap_node(button)

    def close_shade(self):
        self.act("cmd", "statusbar", "collapse")
        self.wait(15, "the notification shade is closed", negate(self.shade_open))

    def go_home(self):
        self.key("HOME")
        self.wait(15, "the launcher has focus", negate(self.avoska_on_top))

    def open_app(self):
        self.act("am", "start", "-W", "-n", f"{PKG}/.MainActivity")
        self.wait(30, "Avoska has focus", self.avoska_on_top)

    def type_device_id(self, device_id, until):
        digits = device_id.replace("-", "")

        def field_text():
            field = self.field()
            return field.get("text", "") if field is not None else None

        for attempt in range(1, 4):
            self.wait(20, "the device ID field", self.query, lambda: self.field() is not None)
            self.tap_node(self.field())
            self.wait(20, "the device ID field has focus", self.query, lambda: (
                (field := self.field()) is not None and field.get("focused") == "true"
            ))
            if field_text():
                self.key("MOVE_END")
                self.act("input", "keyevent", *(["KEYCODE_DEL"] * 70))
                self.wait(20, "the device ID field is empty", self.query, lambda: field_text() == "")
            # Temporary probe: the whole ID at once, and four times more after clearing it.
            for number in range(5):
                self.act("input", "text", digits)
                seen = []
                ok, _ = until(5, "the whole ID", lambda: self.query(lambda: (seen.append(field_text()) or field_text() == digits)))
                self.log(f"PROBE whole ID {number}: {ok} {len(seen[-1]) if seen and seen[-1] else seen} of {len(digits)}")
                self.key("MOVE_END")
                self.act("input", "keyevent", *(["KEYCODE_DEL"] * 70))
                self.wait(20, "the device ID field is empty", self.query, lambda: field_text() == "")
            for start in range(0, len(digits), 8):
                chunk = digits[start:start + 8]
                expected = digits[:start + len(chunk)]
                self.act("input", "text", chunk)
                ok, _ = until(20, f"the field shows {expected!r}", lambda: self.query(lambda: field_text() == expected))
                if not ok:
                    break
            else:
                self.log(f"CHECK ok: typed the peer's device ID into the field (attempt {attempt})")
                return
            self.log(f"typing attempt {attempt} left {field_text()!r}")
        raise Failure("could not type the device ID")
