//go:build noassets

package engine

// A phone that comes back under its previous device ID, as after a restore:
// real computers must take it back without a question and lose nothing.

import (
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
)

// install gives the stopped phone n the identity of from, as a restore does.
func (n *node) install(from *node) {
	n.t.Helper()
	read := func(name string) string { return string(must(os.ReadFile(filepath.Join(from.home, name)))) }
	id, err := bridge.InstallIdentity(n.home, read("cert.pem"), read("key.pem"))
	if err != nil {
		n.t.Fatal(err)
	}
	if id != from.id.String() {
		n.t.Fatalf("installed %s, want %s", id, from.id)
	}
	n.id = from.id
}

func (n *node) pending(what string) map[string]any {
	n.t.Helper()
	pending := map[string]any{}
	n.get("/rest/cluster/pending/"+what, &pending)
	return pending
}

// share adds the phone n to the running computer p and its folder.
func (p *node) share(n *node) {
	p.t.Helper()
	device := map[string]any{"deviceID": n.id.String(), "name": n.name, "addresses": []string{"dynamic"}}
	if err := p.do("PUT", "/rest/config/devices/"+n.id.String(), device, nil); err != nil {
		p.t.Fatal(err)
	}
	var folder config.FolderConfiguration
	p.get("/rest/config/folders/"+folderID, &folder)
	p.patchFolder(map[string]any{"devices": append(folder.Devices, config.FolderDeviceConfiguration{DeviceID: n.id})})
}

// The kept ID over an empty database (a reinstall) and over the database of
// another identity in use (a restore from Settings). Earlier changes of the
// phone carry its short ID in the computers' versions; one of them happened
// while a computer was off.
func TestKeptIdentityResumesSync(t *testing.T) {
	defer setCloseTimeout(time.Second)()
	for _, name := range []string{"empty database", "database of another identity"} {
		t.Run(name, func(t *testing.T) {
			files := map[string][]byte{
				"keep.bin": randomData(1, 1000), "old.bin": randomData(2, 100<<10),
				"gone.bin": randomData(3, 1000), "late.bin": randomData(4, 1000), "last.bin": randomData(5, 1000),
			}
			g := newGroup(t, 2, files)
			for file := range files {
				g.hold(file)
			}
			old, second := g.phone, g.peers[1]
			apply := func(changes ...change) {
				t.Helper()
				for _, c := range changes {
					if got := g.apply(c, stageAll); got != applied {
						t.Fatalf("%+v: %s %+v", c, got, g.last)
					}
				}
				g.waitSettled()
			}
			clip := randomData(6, 100<<10)
			writeWithTime(t, g.libPath("new/clip.bin"), clip, time.Now().Add(-time.Minute))
			apply(change{Kind: "new", To: "new/clip.bin"},
				change{Kind: "rename", From: "old.bin", To: "new/renamed.bin"},
				change{Kind: "delete", From: "gone.bin"})
			second.stop()
			apply(change{Kind: "delete", From: "late.bin"})
			old.stop()

			phone := newNode(t, "phone again")
			other := phone.id
			g.phone = phone
			library := filepath.Join(filepath.Dir(phone.home), "library")
			if err := os.Rename(g.library, library); err != nil {
				t.Fatal(err)
			}
			g.library = library
			if name == "empty database" {
				phone.install(old)
				g.configurePhone()
			} else {
				g.peers[0].share(phone)
				g.configurePhone()
				g.startPhone()
				phone.stop()
				phone.install(old)
			}
			before, sequence := snapshots(t, g), g.peers[0].status().Sequence
			unasked := func() {
				t.Helper()
				for _, n := range g.all() {
					if !n.running() {
						continue
					}
					for _, what := range []string{"devices", "folders"} {
						if p := n.pending(what); len(p) != 0 {
							t.Fatalf("%s asks about %s: %v", n.name, what, p)
						}
					}
				}
			}

			g.startPhone()
			var devices []config.DeviceConfiguration
			phone.get("/rest/config/devices", &devices)
			if slices.ContainsFunc(devices, func(d config.DeviceConfiguration) bool { return d.DeviceID == other }) {
				t.Fatal("the replaced ID stayed as a computer")
			}
			unasked()
			if after := g.peers[0].status().Sequence; after != sequence {
				t.Fatalf("the computer's index went from %d to %d", sequence, after)
			}
			assertPeers(t, g, before, nil, nil)
			assertRestored(t, g)

			// The computer that was off gets the last change and nothing else.
			second.startSubprocess()
			g.waitSettled()
			unasked()
			assertPeers(t, g, before, []string{"late.bin"}, nil)
			first, converged := snapshot(t, g.peers[0]), snapshot(t, second)
			if !maps.EqualFunc(first, converged, func(a, b fileState) bool { return a.sum == b.sum }) {
				t.Fatalf("the computers differ: %v, %v", first, converged)
			}

			// Changes of files the phone changed before go on from their versions.
			before = snapshots(t, g)
			apply(change{Kind: "rename", From: "new/renamed.bin", To: "new/again.bin"},
				change{Kind: "delete", From: "new/clip.bin"},
				change{Kind: "delete", From: "last.bin"})
			assertPeers(t, g, before, []string{"new/renamed.bin", "new/clip.bin", "last.bin"}, map[string][]byte{"new/again.bin": files["old.bin"]})
			for _, p := range g.peers {
				for file := range walkFiles(p.dir) {
					if strings.Contains(file, "sync-conflict") {
						t.Fatalf("%s has %s", p.name, file)
					}
				}
			}
			unasked()
			assertRestored(t, g)
		})
	}
}

// A change the computers took before the app recorded its end, and a restored
// ID installed before the next attempt, twice: the attempt still finds the
// change done, so the app neither drops it nor sends it under another name.
func TestChangeAcrossInstalledIdentity(t *testing.T) {
	defer setCloseTimeout(time.Second)()
	files := map[string][]byte{
		"keep.bin": randomData(1, 1000), "renamed.bin": randomData(2, 100<<10), "moved.bin": randomData(3, 100<<10),
		"gone.bin": randomData(4, 100<<10), "photos/a.bin": randomData(5, 100<<10), "photos/sub/b.bin": randomData(6, 100<<10),
	}
	clip := randomData(7, 100<<10)
	directory := change{Kind: "rename", From: "photos", To: "archive/photos", Directory: true,
		Files: []string{"a.bin", "sub/b.bin"}, Dirs: []string{"sub"}}
	for _, c := range []struct {
		name string
		change
		removed []string
		added   map[string][]byte
	}{
		{"new", change{Kind: "new", To: "clip.bin"}, nil, map[string][]byte{"clip.bin": clip}},
		{"rename", change{Kind: "rename", From: "renamed.bin", To: "other.bin"},
			[]string{"renamed.bin"}, map[string][]byte{"other.bin": files["renamed.bin"]}},
		{"move", change{Kind: "rename", From: "moved.bin", To: "archive/moved.bin"},
			[]string{"moved.bin"}, map[string][]byte{"archive/moved.bin": files["moved.bin"]}},
		{"move a folder", directory, []string{"photos/a.bin", "photos/sub/b.bin"},
			map[string][]byte{"archive/photos/a.bin": files["photos/a.bin"], "archive/photos/sub/b.bin": files["photos/sub/b.bin"]}},
		{"delete", change{Kind: "delete", From: "gone.bin"}, []string{"gone.bin"}, nil},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := newGroup(t, 2, files)
			for file := range files {
				g.hold(file)
			}
			ids := []*node{newNode(t, "second ID"), newNode(t, "third ID")}
			for _, p := range g.peers {
				for _, id := range ids {
					p.share(id)
				}
			}
			if c.Kind == "new" {
				writeWithTime(t, g.libPath(c.To), clip, time.Now().Add(-time.Minute))
			}
			before := snapshots(t, g)
			g.applyInChild(c.change, stageConfirm)
			g.waitSettled()
			for _, id := range ids {
				g.phone.kill()
				g.phone.install(id)
				g.applyInChild(c.change, stageConfirm)
				g.waitSettled()
			}
			g.phone.kill()
			g.phone.startBridge()
			g.waitSettled()
			if got := g.apply(c.change, stageAll); got != applied {
				t.Fatalf("run again: %s %+v", got, g.last)
			}
			g.waitSettled()
			assertPeers(t, g, before, c.removed, c.added)
			assertRestored(t, g)
		})
	}
}
