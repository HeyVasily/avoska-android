//go:build noassets

package engine

// Changes made on the phone, through the bridge's StartChange (see
// engine/bridge/change.go). The phone's Syncthing folder stays receive-only
// with the ignore set "*"; the files the user keeps live in the app's library
// outside it. These helpers play the app's part: the library, and running a
// change again after a kill.

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
)

// cutOffQuiet is how long the computers must stay unchanged after the phone
// is gone; they exchange what they have within a second.
const cutOffQuiet = 1500 * time.Millisecond

// group is a phone and computers sharing folderID. The computers share it
// with each other too, as a user's computers do.
type group struct {
	t       *testing.T
	phone   *node
	peers   []*node
	library string // the app's own copies, outside the Syncthing folder
	job     string // the bridge's ID of the last change
	running change
	last    changeProgress
	phones  []string // the phone's IDs in the attempts, as the app records them
}

// newGroup starts the computers with files on the first one, then the phone
// in the bridge the way the app accepts a folder (receive-only, paused, "*",
// unpaused), and waits until every device has every other device's index.
func newGroup(t *testing.T, peers int, files map[string][]byte, tweaks ...func(*config.FolderConfiguration)) *group {
	t.Helper()
	g := &group{t: t, phone: newNode(t, "phone")}
	g.library = filepath.Join(filepath.Dir(g.phone.home), "library")
	for i := range peers {
		g.peers = append(g.peers, newNode(t, fmt.Sprintf("computer%d", i+1)))
	}
	for name, data := range files {
		g.peers[0].writeFile(name, data)
		// A computer's usual mode; the library copies are 0600.
		if err := os.Chmod(g.peers[0].path(name), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	for _, p := range g.peers {
		var others []*node
		for _, o := range g.all() {
			if o != p {
				others = append(others, o)
			}
		}
		cfg := p.baseConfig(others...)
		p.folderConfig(&cfg, config.FolderTypeSendReceive, others...)
		// Only the phone dials the computers, over one connection, as in
		// bridgeIndexPairOpts: a second full index could briefly hide rows.
		phone, _, _ := cfg.Device(g.phone.id)
		phone.Addresses = []string{"dynamic"}
		cfg.SetDevice(phone)
		p.writeConfig(cfg)
	}
	g.configurePhone(tweaks...)

	for _, p := range g.peers {
		p.startSubprocess()
	}
	g.peers[0].scan()
	g.startPhone()
	return g
}

// configurePhone writes the phone's config with the computers and the folder, paused.
func (g *group) configurePhone(tweaks ...func(*config.FolderConfiguration)) {
	g.t.Helper()
	cfg := g.phone.baseConfig(g.peers...)
	f := g.phone.folderConfig(&cfg, config.FolderTypeReceiveOnly, g.peers...)
	appFolderSettings(f)
	for _, tweak := range tweaks {
		tweak(f)
	}
	for _, p := range g.peers {
		d, _, _ := cfg.Device(p.id)
		d.RawNumConnections = 1
		cfg.SetDevice(d)
	}
	g.phone.writeConfig(cfg)
}

// startPhone starts a configured phone, finishes its folder as an accept does
// and waits until it has settled with the running computers.
func (g *group) startPhone() {
	g.t.Helper()
	g.phone.startBridge()
	g.phone.setIgnoreAll()
	g.phone.patchFolder(map[string]any{"paused": false})
	g.waitSettled()
}

// appFolderSettings sets what the app's accepted folder (newFolderConfig in
// RestJson.kt) sets on top of Syncthing's folder defaults: paused, no
// watcher, no periodic rescans, permissions ignored and no conflict copies.
func appFolderSettings(f *config.FolderConfiguration) {
	f.Paused = true
	f.FSWatcherEnabled = false
	f.RescanIntervalS = 0
	f.IgnorePerms = true
	f.MaxConflicts = 0
	f.Versioning = config.VersioningConfiguration{Type: "trashcan"}
}

func (g *group) all() []*node { return append([]*node{g.phone}, g.peers...) }

// waitSettled waits until every running device is connected to every other
// running one, has its current index, and the computers need nothing.
func (g *group) waitSettled() {
	g.t.Helper()
	all := g.all()
	var last string
	settled := func() bool {
		seq := map[*node]int64{}
		all := slices.DeleteFunc(slices.Clone(all), func(n *node) bool { return !n.running() })
		for _, n := range all {
			var s folderStatus
			if err := n.do("GET", "/rest/db/status?folder="+folderID, nil, &s); err != nil {
				last = err.Error()
				return false
			}
			seq[n] = s.Sequence
			if n != g.phone && !n.synced() {
				last = fmt.Sprintf("%s not synced: %+v", n.name, s)
				return false
			}
		}
		for _, n := range all {
			for _, m := range all {
				if n == m {
					continue
				}
				if !n.connectedTo(m) {
					last = n.name + " not connected to " + m.name
					return false
				}
				var c completion
				if err := n.do("GET", "/rest/db/completion?folder="+folderID+"&device="+m.id.String(), nil, &c); err != nil {
					last = err.Error()
					return false
				}
				if c.RemoteState != "valid" || c.Sequence != seq[m] {
					last = fmt.Sprintf("%s sees %s at %+v, has %d", n.name, m.name, c, seq[m])
					return false
				}
			}
		}
		// A computer that got an index after its status was read above
		// needs files now or has a new sequence: check both again.
		for _, n := range all {
			var s folderStatus
			if err := n.do("GET", "/rest/db/status?folder="+folderID, nil, &s); err != nil {
				last = err.Error()
				return false
			}
			if s.Sequence != seq[n] || n != g.phone && !n.synced() {
				last = fmt.Sprintf("%s changed during the check: %+v", n.name, s)
				return false
			}
		}
		return true
	}
	for start := time.Now(); !settled(); time.Sleep(50 * time.Millisecond) {
		if time.Since(start) > waitTimeout {
			g.t.Fatalf("devices not settled after %v: %s", waitTimeout, last)
		}
	}
}

// dbEntry is one side of /rest/db/file.
type dbEntry struct {
	Name       string    `json:"name"`
	Type       string    `json:"type"`
	Size       int64     `json:"size"`
	Deleted    bool      `json:"deleted"`
	Invalid    bool      `json:"invalid"`
	Ignored    bool      `json:"ignored"`
	Modified   time.Time `json:"modified"`
	ModifiedBy string    `json:"modifiedBy"`
	Version    []string  `json:"version"`
	BlocksHash []byte    `json:"blocksHash"`
}

func (e dbEntry) exists() bool { return e.Name != "" }

// live is a valid, present regular file.
func (e dbEntry) live() bool {
	return e.exists() && !e.Deleted && !e.Invalid && strings.HasSuffix(e.Type, "FILE")
}

type dbFile struct {
	Global       dbEntry          `json:"global"`
	Local        dbEntry          `json:"local"`
	Availability []dbAvailability `json:"availability"`
}

type dbAvailability struct {
	ID            string `json:"id"`
	FromTemporary bool   `json:"fromTemporary"`
}

// dbFile returns what n knows about name; both sides are empty when n has
// no entry at all.
func (n *node) dbFile(name string) dbFile {
	n.t.Helper()
	var f dbFile
	err := n.do("GET", "/rest/db/file?folder="+folderID+"&file="+url.QueryEscape(name), nil, &f)
	if err != nil && !strings.Contains(err.Error(), "404") {
		n.t.Fatalf("%s: %v", n.name, err)
	}
	return f
}

func (n *node) ignores() []string {
	n.t.Helper()
	var resp struct {
		Ignore []string `json:"ignore"`
	}
	n.get("/rest/db/ignores?folder="+folderID, &resp)
	return resp.Ignore
}

func (n *node) folderType() string {
	n.t.Helper()
	var f struct {
		Type string `json:"type"`
	}
	n.get("/rest/config/folders/"+folderID, &f)
	return f.Type
}

// change is one change the user makes on the phone.
type change struct {
	Kind string `json:"kind"` // "new", "delete" or "rename"
	From string `json:"from,omitempty"`
	To   string `json:"to,omitempty"`
	// A directory change: its files and subdirectories, relative to From.
	Directory bool     `json:"directory,omitempty"`
	Files     []string `json:"files,omitempty"`
	Dirs      []string `json:"dirs,omitempty"`
}

func (c change) paths() []string {
	var ps []string
	for _, p := range []string{c.From, c.To} {
		if p != "" {
			ps = append(ps, p)
		}
	}
	return ps
}

// source is the library file whose content the change publishes or removes.
func (c change) source() string {
	if c.Kind == "new" {
		return c.To
	}
	return c.From
}

// stage names a bridge stage after which a change can be held.
type stage string

const (
	stageAll      stage = ""
	stageAdopt    stage = "adopt"
	stageSendOnly stage = "switch"
	stageDisk     stage = "disk"
	stageScan     stage = "scan"
	stageConfirm  stage = "confirm"
	stageRestore  stage = "restore"
)

type outcome string

const (
	applied    outcome = "applied"    // a computer has the phone's change
	superseded outcome = "superseded" // a concurrent change on a computer won
	refused    outcome = "refused"    // a path no longer holds the phone's copy
	stopped    outcome = "stopped"    // the change is held after a stage
	cancelled  outcome = "cancelled"
	failed     outcome = "failed"
)

func (g *group) libPath(name string) string {
	return filepath.Join(g.library, filepath.FromSlash(name))
}

func (g *group) journalPath() string { return filepath.Join(g.phone.home, "phone-change.json") }

// hold copies a file of the first computer into the library with its
// modification time, as a finished download leaves it.
func (g *group) hold(name string) {
	g.t.Helper()
	copyWithTime(g.t, g.peers[0].path(name), g.libPath(name))
}

func copyWithTime(t *testing.T, src, dst string) {
	t.Helper()
	data, err := os.ReadFile(src)
	if err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(src)
	if err != nil {
		t.Fatal(err)
	}
	writeWithTime(t, dst, data, info.ModTime())
}

func writeWithTime(t *testing.T, path string, data []byte, mtime time.Time) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, mtime, mtime); err != nil {
		t.Fatal(err)
	}
}

// changeJSON is StartChange's argument for c.
func (g *group) changeJSON(c change) string {
	g.t.Helper()
	if id := g.phone.id.String(); !slices.Contains(g.phones, id) {
		g.phones = append(g.phones, id)
	}
	req := map[string]any{"id": "test", "kind": c.Kind, "from": c.From, "to": c.To, "phones": g.phones}
	if c.Directory {
		var files []map[string]string
		for _, name := range c.Files {
			files = append(files, map[string]string{"name": name, "source": g.libPath(c.From + "/" + name)})
		}
		req["directory"], req["files"], req["dirs"] = true, files, c.Dirs
	} else {
		req["source"] = g.libPath(c.source())
	}
	data, err := json.Marshal(req)
	if err != nil {
		g.t.Fatal(err)
	}
	return string(data)
}

// changeProgress is the bridge's ChangeProgress.
type changeProgress struct {
	State       string
	Stage       string
	Held        bool
	Reason      string
	Error       string
	SpaceNeeded int64
	SpaceFree   int64
	ConfirmedBy string
	Partial     bool
	Mine        []string
	KeptDirs    []string
	Results     []struct{ Name string }
	Result      *struct {
		Size       int64
		BlocksHash string
		ModTime    time.Time
		Version    string
	}
}

// apply starts c in the phone's bridge. With a stage it returns once the
// change is held after that stage; otherwise once it ends, after the
// library took an applied change.
func (g *group) apply(c change, until stage) outcome {
	g.t.Helper()
	if err := bridge.SetChangeHoldForTest(string(until)); err != nil {
		g.t.Fatal(err)
	}
	id, err := bridge.StartChange(folderID, g.changeJSON(c))
	if err != nil {
		g.t.Fatalf("start %+v: %v", c, err)
	}
	g.job, g.running = id, c
	return g.wait()
}

// resume lets the held change go on to its end.
func (g *group) resume() outcome {
	g.t.Helper()
	if err := bridge.ResumeChangeForTest(g.job); err != nil {
		g.t.Fatal(err)
	}
	return g.wait()
}

// cancel cancels the held or running change.
func (g *group) cancel() outcome {
	g.t.Helper()
	if err := bridge.CancelChange(g.job); err != nil {
		g.t.Fatal(err)
	}
	return g.wait()
}

func (g *group) progress() changeProgress {
	g.t.Helper()
	data, err := bridge.ChangeProgress(g.job)
	if err != nil {
		g.t.Fatal(err)
	}
	var p changeProgress
	if err := json.Unmarshal([]byte(data), &p); err != nil {
		g.t.Fatal(err)
	}
	return p
}

func (g *group) wait() outcome {
	g.t.Helper()
	var p changeProgress
	waitFor(g.t, waitTimeout, "the change to stop", func() bool {
		p = g.progress()
		return p.Held || p.State != "running"
	})
	g.last = p
	if p.Held {
		return stopped
	}
	if p.State == "failed" && p.Reason != "no-space" {
		g.t.Fatalf("change failed: %+v", p)
	}
	if p.State == "applied" {
		g.finishLibrary(g.running)
	}
	return outcome(p.State)
}

// finishLibrary applies an accepted change to the library, as the app does.
func (g *group) finishLibrary(c change) {
	g.t.Helper()
	switch {
	case c.Directory && c.Kind == "delete":
		if err := os.RemoveAll(g.libPath(c.From)); err != nil {
			g.t.Fatal(err)
		}
	case c.Directory:
		if err := os.MkdirAll(filepath.Dir(g.libPath(c.To)), 0o700); err != nil {
			g.t.Fatal(err)
		}
		if err := os.Rename(g.libPath(c.From), g.libPath(c.To)); err != nil {
			g.t.Fatal(err)
		}
	case c.Kind == "delete":
		removeWithEmptyParents(g.t, g.library, c.From)
	case c.Kind == "rename":
		if err := os.MkdirAll(filepath.Dir(g.libPath(c.To)), 0o700); err != nil {
			g.t.Fatal(err)
		}
		if err := os.Rename(g.libPath(c.From), g.libPath(c.To)); err != nil {
			g.t.Fatal(err)
		}
		removeWithEmptyParents(g.t, g.library, filepath.ToSlash(filepath.Dir(c.From))+"/")
	}
}

// removeWithEmptyParents removes root/name if present, then its parent
// directories inside root while they are empty.
func removeWithEmptyParents(t *testing.T, root, name string) {
	t.Helper()
	path := filepath.Join(root, filepath.FromSlash(strings.TrimSuffix(name, "/")))
	if !strings.HasSuffix(name, "/") {
		if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
			t.Fatal(err)
		}
		path = filepath.Dir(path)
	}
	for path != root && strings.HasPrefix(path, root+string(filepath.Separator)) {
		if err := os.Remove(path); err != nil {
			break // not empty, or already gone
		}
		path = filepath.Dir(path)
	}
}

// fileState is what the tests compare in a computer's folder.
type fileState struct {
	sum   [32]byte
	mtime time.Time
	inode uint64
}

func snapshot(t *testing.T, n *node) map[string]fileState {
	t.Helper()
	out := map[string]fileState{}
	for name := range walkFiles(n.dir) {
		data, err := os.ReadFile(n.path(name))
		if err != nil {
			t.Fatal(err)
		}
		info, err := os.Stat(n.path(name))
		if err != nil {
			t.Fatal(err)
		}
		out[name] = fileState{sha256.Sum256(data), info.ModTime(), info.Sys().(*syscall.Stat_t).Ino}
	}
	return out
}

func snapshots(t *testing.T, g *group) []map[string]fileState {
	t.Helper()
	var out []map[string]fileState
	for _, p := range g.peers {
		out = append(out, snapshot(t, p))
	}
	return out
}

// assertPeers checks that each computer's folder equals its snapshot before,
// except that removed names are gone and added names hold the given content.
func assertPeers(t *testing.T, g *group, before []map[string]fileState, removed []string, added map[string][]byte) {
	t.Helper()
	for i, p := range g.peers {
		now := snapshot(t, p)
		for name, was := range before[i] {
			if slices.Contains(removed, name) {
				if _, ok := now[name]; ok {
					t.Errorf("%s still has %s", p.name, name)
				}
				continue
			}
			if _, ok := added[name]; ok {
				continue
			}
			if now[name] != was {
				t.Errorf("%s: %s changed", p.name, name)
			}
		}
		for name, data := range added {
			if now[name].sum != sha256.Sum256(data) {
				t.Errorf("%s: %s does not hold the phone's content", p.name, name)
			}
		}
		for name := range now {
			_, had := before[i][name]
			if _, ok := added[name]; !had && !ok {
				t.Errorf("%s: unexpected %s", p.name, name)
			}
		}
	}
}

// contents returns the SHA-256 of every file in n's folder; false when one
// went away while it was read.
func contents(n *node) (map[string][32]byte, bool) {
	out := map[string][32]byte{}
	for name := range walkFiles(n.dir) {
		data, err := os.ReadFile(n.path(name))
		if err != nil {
			return nil, false
		}
		out[name] = sha256.Sum256(data)
	}
	return out, true
}

// assertCutOff checks what a change leaves on the computers when the phone
// is killed and never comes back, as after a reset of the app: each running
// computer settles on its files from before or on the whole change, never on
// a part of it.
func assertCutOff(t *testing.T, g *group, before []map[string]fileState, removed []string, added map[string][]byte) {
	t.Helper()
	whole := func(i int, p *node) bool {
		now, ok := contents(p)
		if !ok {
			return false
		}
		old, done := map[string][32]byte{}, map[string][32]byte{}
		for name, was := range before[i] {
			old[name] = was.sum
			if !slices.Contains(removed, name) {
				done[name] = was.sum
			}
		}
		for name, data := range added {
			done[name] = sha256.Sum256(data)
		}
		return maps.Equal(now, old) || maps.Equal(now, done)
	}
	var since time.Time
	waitFor(t, waitTimeout, "the computers to hold the old files or the whole change", func() bool {
		for i, p := range g.peers {
			if p.running() && !whole(i, p) {
				since = time.Time{}
				return false
			}
		}
		if since.IsZero() {
			since = time.Now()
		}
		return time.Since(since) > cutOffQuiet
	})
}

// assertRestored checks the phone's steady state: receive-only, "*", no
// copies in the folder and no journal.
func assertRestored(t *testing.T, g *group) {
	t.Helper()
	if typ := g.phone.folderType(); typ != "receiveonly" {
		t.Fatalf("phone folder is %s", typ)
	}
	if ign := g.phone.ignores(); !slices.Equal(ign, []string{"*"}) {
		t.Fatalf("phone ignores %q", ign)
	}
	assertOnlyIgnore(t, g.phone)
	if _, err := os.Stat(g.journalPath()); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("journal left: %v", err)
	}
	var s struct {
		ReceiveOnlyChangedFiles int `json:"receiveOnlyChangedFiles"`
	}
	g.phone.get("/rest/db/status?folder="+folderID, &s)
	if s.ReceiveOnlyChangedFiles != 0 {
		t.Fatalf("phone has %d receive-only changes", s.ReceiveOnlyChangedFiles)
	}
}

func peerSequences(t *testing.T, g *group) []int64 {
	t.Helper()
	var out []int64
	for _, p := range g.peers {
		out = append(out, p.status().Sequence)
	}
	return out
}

// A new file at a path the computers lack reaches every computer, and
// nothing else in their folders changes.
func TestPhoneChangeNewFile(t *testing.T) {
	files := map[string][]byte{"video/a.mkv": randomData(1, 300<<10), "notes/b.txt": randomData(2, 1000)}
	g := newGroup(t, 2, files)
	g.hold("video/a.mkv")
	before := snapshots(t, g)
	added := map[string][]byte{"inbox/clip.mkv": randomData(3, 1<<20), "video/clip.mkv": randomData(4, 1<<20)}
	for _, name := range []string{"inbox/clip.mkv", "video/clip.mkv"} { // a new and an existing directory
		writeWithTime(t, g.libPath(name), added[name], time.Now().Add(-time.Minute))
		if got := g.apply(change{Kind: "new", To: name}, stageAll); got != applied {
			t.Fatalf("%s: change %s", name, got)
		}
		if r := g.last.Result; r == nil || r.Size != int64(len(added[name])) || g.last.ConfirmedBy == "" {
			t.Fatalf("%s: progress %+v", name, g.last)
		}
	}
	g.waitSettled()
	assertPeers(t, g, before, nil, added)
	assertRestored(t, g)
	for _, p := range g.peers {
		f := p.dbFile("video/a.mkv")
		if f.Global.ModifiedBy == g.phone.id.Short().String() {
			t.Fatalf("%s: video/a.mkv modified by the phone", p.name)
		}
		if d := p.dbFile("video"); d.Global.ModifiedBy == g.phone.id.Short().String() {
			t.Fatalf("%s: existing directory announced by the phone", p.name)
		}
	}
}

// The restore leaves the phone's view and the computers' folders unchanged,
// and the bridge still downloads afterwards, including the phone's own file.
// While the change runs, a download is refused.
func TestPhoneChangeRestoreKeepsIndex(t *testing.T) {
	files := map[string][]byte{"video/a.mkv": randomData(1, 300<<10)}
	g := newGroup(t, 1, files)
	clip := randomData(3, 400<<10)
	writeWithTime(t, g.libPath("inbox/clip.mkv"), clip, time.Now().Add(-time.Minute))
	c := change{Kind: "new", To: "inbox/clip.mkv"}
	if got := g.apply(c, stageConfirm); got != stopped {
		t.Fatalf("change %s", got)
	}
	if _, err := bridge.StartDownload(folderID, `["video/a.mkv"]`, g.phone.downloadTempDir()); err == nil {
		t.Fatal("a download started while a change runs")
	}
	if _, err := bridge.StartChange(folderID, g.changeJSON(change{Kind: "delete", From: "video/a.mkv"})); err == nil {
		t.Fatal("a second change started")
	}
	g.waitSettled()
	globals := func() string {
		data, err := bridge.GlobalTree(folderID, "", -1)
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	tree, before, seqs := globals(), snapshots(t, g), peerSequences(t, g)
	// The Resilience harness resumes the latest change without its ID.
	if err := bridge.ResumeChangeForTest(""); err != nil {
		t.Fatal(err)
	}
	if got := g.wait(); got != applied {
		t.Fatalf("change %s", got)
	}
	if err := bridge.ResumeChangeForTest(""); err != nil {
		t.Fatalf("resume without a held change: %v", err)
	}
	g.waitSettled()
	if after := globals(); after != tree {
		t.Fatalf("phone's global tree changed by the restore:\n%s\n%s", tree, after)
	}
	assertPeers(t, g, before, nil, nil)
	if after := peerSequences(t, g); !slices.Equal(after, seqs) {
		t.Fatalf("computer sequences %v, before restore %v", after, seqs)
	}
	assertRestored(t, g)

	// The computer changes a file; the phone downloads it and its own file.
	updated := randomData(4, 200<<10)
	g.peers[0].writeFile("video/a.mkv", updated)
	g.peers[0].scan()
	g.waitSettled()
	root := g.phone.downloadTempDir()
	finishedDownload(t, startDownload(t, root, "video/a.mkv", "inbox/clip.mkv"))
	assertFile(t, root, "video/a.mkv", updated)
	assertFile(t, root, "inbox/clip.mkv", clip)
	assertRestored(t, g)
}

// Releasing the hold without an ID, as the Resilience harness does, also
// lets a change go on that started under the hold but has not reached it.
func TestPhoneChangeReleaseBeforeTheHold(t *testing.T) {
	g := newGroup(t, 1, map[string][]byte{"video/a.mkv": randomData(1, 300<<10)})
	writeWithTime(t, g.libPath("inbox/clip.mkv"), randomData(3, 400<<10), time.Now().Add(-time.Minute))
	c := change{Kind: "new", To: "inbox/clip.mkv"}
	if err := bridge.SetChangeHoldForTest(string(stageScan)); err != nil {
		t.Fatal(err)
	}
	id, err := bridge.StartChange(folderID, g.changeJSON(c))
	if err != nil {
		t.Fatal(err)
	}
	g.job, g.running = id, c
	if err := bridge.SetChangeHoldForTest(""); err != nil {
		t.Fatal(err)
	}
	if err := bridge.ResumeChangeForTest(""); err != nil {
		t.Fatal(err)
	}
	if got := g.wait(); got != applied {
		t.Fatalf("change %s: %+v", got, g.last)
	}
}

// A copy with the global content takes the global version, so unignoring
// and scanning it announces nothing, also once send-only. A copy with
// another modification time is not adopted, and the change is refused.
func TestPhoneChangeHeldFileAnnouncesNothing(t *testing.T) {
	files := map[string][]byte{"video/a.mkv": randomData(1, 300<<10), "video/b.mkv": randomData(2, 300<<10)}
	g := newGroup(t, 1, files)
	g.hold("video/a.mkv")
	before, seqs := snapshots(t, g), peerSequences(t, g)
	global := g.phone.dbFile("video/a.mkv").Global

	c := change{Kind: "delete", From: "video/a.mkv"}
	if got := g.apply(c, stageSendOnly); got != stopped {
		t.Fatalf("adopt: %s", got)
	}
	local := g.phone.dbFile("video/a.mkv").Local
	if local.Invalid || !slices.Equal(local.Version, global.Version) || local.ModifiedBy != global.ModifiedBy {
		t.Fatalf("held copy: local %+v, global %+v", local, global)
	}
	g.waitSettled()
	if after := peerSequences(t, g); !slices.Equal(after, seqs) {
		t.Fatalf("computer sequences %v, before %v", after, seqs)
	}
	if f := g.peers[0].dbFile("video/a.mkv"); !slices.Equal(f.Global.Version, global.Version) {
		t.Fatalf("computer's version %v, was %v", f.Global.Version, global.Version)
	}
	if got := g.cancel(); got != cancelled {
		t.Fatalf("cancel: %s", got)
	}
	g.waitSettled()
	assertPeers(t, g, before, nil, nil)
	assertRestored(t, g)
	result(t, "held copy adopted at %v without a computer sequence change", global.Version)

	// The same content with another modification time is a local change.
	writeWithTime(t, g.libPath("video/b.mkv"), files["video/b.mkv"], time.Now().Add(-time.Hour))
	if got := g.apply(change{Kind: "delete", From: "video/b.mkv"}, stageAll); got != refused || g.last.Reason != "not-adopted" {
		t.Fatalf("copy with another mtime: %s %+v", got, g.last)
	}
	g.waitSettled()
	assertPeers(t, g, before, nil, nil)
	if after := peerSequences(t, g); !slices.Equal(after, seqs) {
		t.Fatalf("computer sequences %v after a refused change, before %v", after, seqs)
	}
	assertRestored(t, g)
}

// The bridge gives every folder the settings changes rely on at each start,
// also a folder accepted before it set them: no watcher, no rescans,
// permissions ignored (a 0600 copy of a 0644 file is otherwise a local
// change), no conflict copies.
func TestPhoneChangeFolderSettings(t *testing.T) {
	g := newGroup(t, 1, map[string][]byte{"c.mkv": randomData(5, 1000)}, func(f *config.FolderConfiguration) {
		f.FSWatcherEnabled, f.RescanIntervalS, f.IgnorePerms, f.MaxConflicts = true, 3600, false, 10
		f.Versioning = config.VersioningConfiguration{}
	})
	var f struct {
		FSWatcherEnabled bool `json:"fsWatcherEnabled"`
		RescanIntervalS  int  `json:"rescanIntervalS"`
		IgnorePerms      bool `json:"ignorePerms"`
		MaxConflicts     int  `json:"maxConflicts"`
		Versioning       struct{ Type string }
	}
	g.phone.get("/rest/config/folders/"+folderID, &f)
	if f.FSWatcherEnabled || f.RescanIntervalS != 0 || !f.IgnorePerms || f.MaxConflicts != 0 || f.Versioning.Type != "trashcan" {
		t.Fatalf("folder settings %+v", f)
	}
	g.hold("c.mkv")
	before := snapshots(t, g)
	if got := g.apply(change{Kind: "delete", From: "c.mkv"}, stageAll); got != applied {
		t.Fatalf("delete of a 0644 file: %s %+v", got, g.last)
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"c.mkv"}, nil)
	assertRestored(t, g)
}

// Delete and rename of held files reach every computer; the computers
// detect the rename from the blocks and move their own file.
func TestPhoneChangeDeleteAndRename(t *testing.T) {
	files := map[string][]byte{
		"video/a.mkv": randomData(1, 300<<10), "video/b.mkv": randomData(2, 300<<10),
		"notes/c.txt": randomData(3, 1000), "keep.bin": randomData(4, 1000),
	}
	g := newGroup(t, 2, files)
	for _, name := range []string{"video/a.mkv", "video/b.mkv", "notes/c.txt"} {
		g.hold(name)
	}
	before := snapshots(t, g)

	if got := g.apply(change{Kind: "delete", From: "video/a.mkv"}, stageAll); got != applied {
		t.Fatalf("delete %s", got)
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"video/a.mkv"}, nil)
	if g.has("video/a.mkv") {
		t.Fatal("library still holds the deleted file")
	}

	before = snapshots(t, g)
	for _, c := range []change{
		{Kind: "rename", From: "video/b.mkv", To: "video/b2.mkv"},       // same directory
		{Kind: "rename", From: "notes/c.txt", To: "archive/2026/c.txt"}, // new directory
	} {
		if got := g.apply(c, stageAll); got != applied {
			t.Fatalf("%+v: %s", c, got)
		}
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"video/b.mkv", "notes/c.txt"},
		map[string][]byte{"video/b2.mkv": files["video/b.mkv"], "archive/2026/c.txt": files["notes/c.txt"]})
	for i, p := range g.peers {
		now := snapshot(t, p)
		for from, to := range map[string]string{"video/b.mkv": "video/b2.mkv", "notes/c.txt": "archive/2026/c.txt"} {
			if now[to].inode != before[i][from].inode {
				t.Errorf("%s: %s was not renamed to %s (inode %d, was %d)", p.name, from, to, now[to].inode, before[i][from].inode)
			}
		}
	}
	for _, name := range []string{"video/b2.mkv", "archive/2026/c.txt"} {
		if !g.has(name) {
			t.Errorf("library lacks %s", name)
		}
	}
	assertRestored(t, g)
}

func (g *group) has(name string) bool {
	_, err := os.Stat(g.libPath(name))
	return err == nil
}

// conflictCopies returns the content of Syncthing's conflict copies of
// name in n's folder.
func conflictCopies(t *testing.T, n *node, name string) [][]byte {
	t.Helper()
	ext := filepath.Ext(name)
	prefix := strings.TrimSuffix(name, ext) + ".sync-conflict-"
	var out [][]byte
	for f := range walkFiles(n.dir) {
		if strings.HasPrefix(f, prefix) && strings.HasSuffix(f, ext) {
			data, err := os.ReadFile(n.path(f))
			if err != nil {
				t.Fatal(err)
			}
			out = append(out, data)
		}
	}
	return out
}

// A concurrent change on a computer: whichever side wins, both contents
// survive. When the phone wins, the computer keeps its own as Syncthing's
// conflict copy. When the computer wins, Syncthing keeps nothing of the
// phone's version, so the app publishes it as a new file named like a
// conflict copy. A rename against an edit is partial: the new name is the
// phone's, and the edit keeps the old name.
func TestPhoneChangeConcurrent(t *testing.T) {
	files := map[string][]byte{}
	for _, name := range []string{"older.bin", "newer.bin", "renamed.bin"} {
		files[name] = randomData(uint64(len(name)), 200<<10)
	}
	g := newGroup(t, 2, files)
	defer g.useT(t)
	computer := g.peers[0]
	now := time.Now()

	// The computer edits a file between the phone's disk change and its scan.
	race := func(c change, path string, data []byte, mtime time.Time) outcome {
		t.Helper()
		if got := g.apply(c, stageDisk); got != stopped {
			t.Fatalf("%+v: %s", c, got)
		}
		writeWithTime(t, computer.path(path), data, mtime)
		computer.scan()
		waitFor(t, waitTimeout, "the phone sees the computer's edit", func() bool {
			seen := g.phone.dbFile(path)
			return seen.Global.ModifiedBy == computer.id.Short().String() && !seen.Global.Deleted
		})
		return g.resume()
	}
	present := func(name string, want []byte) {
		t.Helper()
		for _, p := range g.peers {
			got, err := os.ReadFile(p.path(name))
			if err != nil || !bytes.Equal(got, want) {
				t.Errorf("%s: %s does not hold the expected content (%v)", p.name, name, err)
			}
		}
	}
	conflict := func(name string, want []byte) {
		t.Helper()
		for _, p := range g.peers {
			// Each computer that had the losing version may make its own
			// copy; they hold the same content.
			copies := conflictCopies(t, p, name)
			if len(copies) == 0 {
				t.Errorf("%s: no conflict copy of %s", p.name, name)
			}
			for _, c := range copies {
				if !bytes.Equal(c, want) {
					t.Errorf("%s: a conflict copy of %s does not hold the computer's content", p.name, name)
				}
			}
		}
	}

	t.Run("delete wins over an older edit", func(t *testing.T) {
		g.useT(t)
		g.hold("older.bin")
		edit := randomData(10, 100<<10)
		if got := race(change{Kind: "delete", From: "older.bin"}, "older.bin", edit, now.Add(-time.Hour)); got != applied {
			t.Fatalf("change %s", got)
		}
		g.waitSettled()
		for _, p := range g.peers {
			if p.has("older.bin") {
				t.Errorf("%s still has older.bin", p.name)
			}
		}
		conflict("older.bin", edit)
	})
	t.Run("a newer edit wins over the delete", func(t *testing.T) {
		g.useT(t)
		g.hold("newer.bin")
		edit := randomData(11, 100<<10)
		if got := race(change{Kind: "delete", From: "newer.bin"}, "newer.bin", edit, now.Add(time.Hour)); got != superseded {
			t.Fatalf("change %s", got)
		}
		g.waitSettled()
		present("newer.bin", edit)
		if !g.has("newer.bin") {
			t.Fatal("library dropped the file of a superseded delete")
		}
	})
	t.Run("a newer edit makes a rename partial", func(t *testing.T) {
		g.useT(t)
		g.hold("renamed.bin")
		edit := randomData(16, 100<<10)
		c := change{Kind: "rename", From: "renamed.bin", To: "renamed2.bin"}
		if got := race(c, "renamed.bin", edit, now.Add(time.Hour)); got != superseded || !g.last.Partial {
			t.Fatalf("change %s %+v", got, g.last)
		}
		g.waitSettled()
		present("renamed.bin", edit)
		present("renamed2.bin", files["renamed.bin"])
	})
	t.Run("new file wins over an older one", func(t *testing.T) {
		g.useT(t)
		mine, theirs := randomData(12, 100<<10), randomData(13, 100<<10)
		writeWithTime(t, g.libPath("new1.bin"), mine, now)
		if got := race(change{Kind: "new", To: "new1.bin"}, "new1.bin", theirs, now.Add(-time.Hour)); got != applied {
			t.Fatalf("change %s", got)
		}
		g.waitSettled()
		present("new1.bin", mine)
		conflict("new1.bin", theirs)
	})
	t.Run("newer file wins over the new one", func(t *testing.T) {
		g.useT(t)
		mine, theirs := randomData(14, 100<<10), randomData(15, 100<<10)
		writeWithTime(t, g.libPath("new2.bin"), mine, now.Add(-time.Hour))
		if got := race(change{Kind: "new", To: "new2.bin"}, "new2.bin", theirs, now); got != superseded {
			t.Fatalf("change %s", got)
		}
		g.waitSettled()
		present("new2.bin", theirs)
		if copies := conflictCopies(t, computer, "new2.bin"); len(copies) != 0 {
			t.Fatalf("computer made %d conflict copies", len(copies))
		}
		// The app publishes its version under a conflict name.
		name := fmt.Sprintf("new2.sync-conflict-%s-%s.bin", now.Format("20060102-150405"), g.phone.id.Short())
		if err := os.Rename(g.libPath("new2.bin"), g.libPath(name)); err != nil {
			t.Fatal(err)
		}
		if got := g.apply(change{Kind: "new", To: name}, stageAll); got != applied {
			t.Fatalf("conflict copy %s", got)
		}
		g.waitSettled()
		present("new2.bin", theirs)
		present(name, mine)
	})
	assertRestored(t, g)
}

const changeChildEnv = "ENGINE_PHONE_CHANGE_CHILD"

// changeChild is a phone whose bridge runs in a child process, so a test
// can kill it during a change.
type changeChild struct {
	Home, Network, Change, Hold, Out string
}

// TestPhoneChangeChild starts the bridge, writes its API address and key to
// Out, starts the change, writes "held" to Out.held once the change is held,
// and waits to be killed.
func TestPhoneChangeChild(t *testing.T) {
	file := os.Getenv(changeChildEnv)
	if file == "" {
		t.Skip("subprocess entry point")
	}
	data, err := os.ReadFile(file)
	job := decodeBridge[changeChild](t, string(data), err)
	if err := bridge.Start(job.Home, job.Network, ""); err != nil {
		t.Fatal(err)
	}
	api, err := json.Marshal([]string{bridge.APIAddress(), bridge.APIKey()})
	if err != nil {
		t.Fatal(err)
	}
	writeAtomic(t, job.Out, api)
	if err := bridge.SetChangeHoldForTest(job.Hold); err != nil {
		t.Fatal(err)
	}
	id, err := bridge.StartChange(folderID, job.Change)
	if err != nil {
		t.Fatal(err)
	}
	for {
		data, err := bridge.ChangeProgress(id)
		if err != nil {
			t.Fatal(err)
		}
		var p changeProgress
		if err := json.Unmarshal([]byte(data), &p); err != nil {
			t.Fatal(err)
		}
		if p.Held || p.State != "running" {
			writeAtomic(t, job.Out+".held", []byte(data))
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	select {} // until killed
}

func writeAtomic(t *testing.T, path string, data []byte) {
	t.Helper()
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(tmp, path); err != nil {
		t.Fatal(err)
	}
}

// applyInChild stops the phone's bridge and runs c in a child process until
// it is held after stage; the phone's node then talks to the child.
func (g *group) applyInChild(c change, hold stage) {
	g.t.Helper()
	ph := g.phone
	ph.stop()
	out := filepath.Join(g.t.TempDir(), "child")
	job, err := json.Marshal(changeChild{ph.home, ph.bridgeNetwork(), g.changeJSON(c), string(hold), out})
	if err != nil {
		g.t.Fatal(err)
	}
	// A change with many files does not fit in an environment variable.
	writeAtomic(g.t, out+".job", job)
	exe, err := os.Executable()
	if err != nil {
		g.t.Fatal(err)
	}
	logf, err := os.OpenFile(filepath.Join(ph.home, "child.log"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		g.t.Fatal(err)
	}
	cmd := exec.Command(exe, "-test.run=^TestPhoneChangeChild$")
	cmd.Env = append(os.Environ(), changeChildEnv+"="+out+".job")
	cmd.Stdout, cmd.Stderr = logf, logf
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	if err := cmd.Start(); err != nil {
		g.t.Fatal(err)
	}
	ph.cmd, ph.exited = cmd, make(chan struct{})
	go func(c *exec.Cmd, done chan struct{}) {
		_ = c.Wait()
		logf.Close()
		close(done)
	}(cmd, ph.exited)
	var p changeProgress
	waitFor(g.t, waitTimeout, "the child holds the change", func() bool {
		select {
		case <-ph.exited:
			log, _ := os.ReadFile(filepath.Join(ph.home, "child.log"))
			g.t.Fatalf("change child exited: %s", log)
		default:
		}
		data, err := os.ReadFile(out + ".held")
		if err != nil {
			return false
		}
		if err := json.Unmarshal(data, &p); err != nil {
			g.t.Fatal(err)
		}
		return true
	})
	if !p.Held {
		g.t.Fatalf("child's change ended: %+v", p)
	}
	var api []string
	if err := json.Unmarshal(must(os.ReadFile(out)), &api); err != nil {
		g.t.Fatal(err)
	}
	ph.apiAddr, ph.apiKey = api[0], api[1]
}

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

// A kill after every stage: the next start sets receive-only and "*" and
// removes the copies before Syncthing runs the folder; the app then runs
// the change again, which completes an earlier attempt's result or makes the
// change anew. Also a kill once both computers have the change, and once
// only one computer has it while the other is off: then the change runs
// again and is confirmed by that one. Until the phone is back, each computer
// holds the old files or the whole change.
func TestPhoneChangeKill(t *testing.T) {
	defer setCloseTimeout(time.Second)()
	files := map[string][]byte{"keep.bin": randomData(1, 1000)}
	stages := []stage{stageAdopt, stageSendOnly, stageDisk, stageScan, stageConfirm, stageRestore}
	cases := []string{"1", "2", "3", "4", "5", "6", "both", "one"}
	for i, name := range cases {
		files["del-"+name+".bin"] = randomData(uint64(100+i), 300<<10)
		files["ren-"+name+".bin"] = randomData(uint64(200+i), 300<<10)
	}
	g := newGroup(t, 2, files)
	for name := range files {
		g.hold(name)
	}
	defer g.useT(t)
	second := g.peers[1]

	for i, name := range cases {
		for _, c := range []change{
			{Kind: "new", To: "new/" + name + ".bin"},
			{Kind: "delete", From: "del-" + name + ".bin"},
			{Kind: "rename", From: "ren-" + name + ".bin", To: "moved/ren-" + name + ".bin"},
		} {
			t.Run(c.Kind+" "+name, func(t *testing.T) {
				g.useT(t)
				var added map[string][]byte
				var removed []string
				switch c.Kind {
				case "new":
					data := randomData(uint64(300+i), 300<<10)
					writeWithTime(t, g.libPath(c.To), data, time.Now().Add(-time.Minute))
					added = map[string][]byte{c.To: data}
				case "delete":
					removed = []string{c.From}
				case "rename":
					removed = []string{c.From}
					added = map[string][]byte{c.To: files[c.From]}
				}
				before := snapshots(t, g)
				switch name {
				case "both":
					// Both computers have the change; the restore did not run.
					g.applyInChild(c, stageConfirm)
					g.waitSettled()
				case "one":
					// The first computer has the change, the second is off.
					second.stop()
					g.applyInChild(c, stageConfirm)
				default:
					g.applyInChild(c, stages[i])
				}
				g.phone.kill()
				assertCutOff(t, g, before, removed, added)
				if c.Kind == "delete" {
					assertMovedBack(t, g, files, c.From)
				}
				g.phone.startBridge()
				if typ := g.phone.folderType(); typ != "receiveonly" {
					t.Fatalf("phone started %s", typ)
				}
				if ign := g.phone.ignores(); !slices.Equal(ign, []string{"*"}) {
					t.Fatalf("phone started with ignores %q", ign)
				}
				assertOnlyIgnore(t, g.phone)
				if _, err := os.Stat(g.journalPath()); !errors.Is(err, os.ErrNotExist) {
					t.Fatalf("journal left after the start: %v", err)
				}
				g.waitSettled()
				if got := g.apply(c, stageAll); got != applied {
					t.Fatalf("run again: %s %+v", got, g.last)
				}
				if !second.running() {
					second.startSubprocess()
				}
				g.waitSettled()
				assertPeers(t, g, before, removed, added)
				assertRestored(t, g)
			})
		}
	}
}

// assertMovedBack checks, once the phone was killed during a delete of names,
// that each file is in the library or in the folder and never in both, and that
// RestoreMoved alone brings all of them back to the library.
func assertMovedBack(t *testing.T, g *group, files map[string][]byte, names ...string) {
	t.Helper()
	for _, name := range names {
		if exists(t, g.libPath(name)) == exists(t, g.phone.path(name)) {
			t.Fatalf("%s is in both places or in none", name)
		}
	}
	if err := bridge.RestoreMoved(g.phone.home, "[]"); err != nil {
		t.Fatal(err)
	}
	for _, name := range names {
		assertInLibrary(t, g, name, files[name])
	}
	if !exists(t, g.journalPath()) {
		t.Fatal("the journal is gone before the start")
	}
}

// assertInLibrary checks that name is in the library with data, and not in the folder.
func assertInLibrary(t *testing.T, g *group, name string, data []byte) {
	t.Helper()
	if got, err := os.ReadFile(g.libPath(name)); err != nil || !bytes.Equal(got, data) {
		t.Fatalf("the library does not have %s: %v", name, err)
	}
	if exists(t, g.phone.path(name)) {
		t.Fatalf("%s is left in the folder", name)
	}
}

func exists(t *testing.T, path string) bool {
	t.Helper()
	_, err := os.Lstat(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		t.Fatal(err)
	}
	return err == nil
}

// A journal that cannot be read fails the start, so Syncthing never runs
// the folder in an unknown state.
func TestPhoneChangeUnreadableJournal(t *testing.T) {
	g := newGroup(t, 1, map[string][]byte{"a.bin": randomData(1, 1000)})
	g.phone.stop()
	for _, journal := range []string{
		"{",
		`{"version":1,"id":"x","folder":"` + folderID + `","kind":"delete","from":"x\n!","paths":["x\n!"],"dirs":[]}`,
	} {
		writeAtomic(t, g.journalPath(), []byte(journal))
		if err := bridge.Start(g.phone.home, g.phone.bridgeNetwork(), ""); err == nil {
			_ = bridge.Stop()
			t.Fatalf("started with the journal %q", journal)
		}
	}
	if err := os.Remove(g.journalPath()); err != nil {
		t.Fatal(err)
	}
	g.phone.startBridge()
	g.waitSettled()
	assertRestored(t, g)
}

// useT points the group's helpers at t, so a subtest's failure stops that
// subtest.
func (g *group) useT(t *testing.T) {
	g.t = t
	for _, n := range g.all() {
		n.t = t
	}
}

// A computer changes a path while the phone's folder is still receive-only
// with the path unignored: Syncthing pulls the computer's file, the check
// after the switch to send-only refuses the change, and the computers keep
// their content.
func TestPhoneChangeAdoptWindow(t *testing.T) {
	files := map[string][]byte{"r.bin": randomData(1, 200<<10), "d.bin": randomData(2, 200<<10)}
	g := newGroup(t, 2, files)
	defer g.useT(t)
	computer := g.peers[0]
	for i, c := range []change{
		{Kind: "new", To: "n.bin"},
		{Kind: "rename", From: "r.bin", To: "r2.bin"},
		{Kind: "delete", From: "d.bin"},
	} {
		t.Run(c.Kind, func(t *testing.T) {
			g.useT(t)
			if c.Kind == "new" {
				writeWithTime(t, g.libPath(c.To), randomData(10, 100<<10), time.Now().Add(-time.Minute))
			} else {
				g.hold(c.From)
			}
			if got := g.apply(c, stageAdopt); got != stopped {
				t.Fatalf("adopt: %s", got)
			}
			// The computer writes the destination, or edits the deleted file.
			path := c.To
			if c.Kind == "delete" {
				path = c.From
			}
			theirs := randomData(uint64(20+i), 150<<10)
			writeWithTime(t, computer.path(path), theirs, time.Now())
			computer.scan()
			waitFor(t, waitTimeout, "the phone pulls the computer's file", func() bool {
				local := g.phone.dbFile(path).Local
				return local.live() && local.ModifiedBy == computer.id.Short().String() && local.Size == int64(len(theirs))
			})
			g.waitSettled()
			before := snapshots(t, g)
			if got := g.resume(); got != refused || g.last.Reason != "changed-before-switch" {
				t.Fatalf("change after a pull: %s %+v", got, g.last)
			}
			if c.Kind == "delete" {
				// The phone's own copy, not half of an update that the app knows nothing of.
				assertInLibrary(t, g, c.From, files[c.From])
			}
			g.waitSettled()
			assertPeers(t, g, before, nil, nil)
			for _, p := range g.peers {
				got, err := os.ReadFile(p.path(path))
				if err != nil || !bytes.Equal(got, theirs) {
					t.Errorf("%s lost the computer's %s: %v", p.name, path, err)
				}
				if copies := conflictCopies(t, p, path); len(copies) != 0 {
					t.Errorf("%s: %d conflict copies of %s", p.name, len(copies), path)
				}
			}
			assertRestored(t, g)
		})
	}
}

// A computer renames or deletes the file while a delete has it in the folder:
// Syncthing takes the computer's deletion there, and the phone still has its
// copy afterwards, with its time, which Syncthing compares at the next change.
func TestPhoneChangeComputerDeletesInTheWindow(t *testing.T) {
	data := randomData(1, 200<<10)
	g := newGroup(t, 1, map[string][]byte{"s/d.bin": data})
	computer := g.peers[0]
	g.hold("s/d.bin")
	before, err := os.Stat(g.libPath("s/d.bin"))
	if err != nil {
		t.Fatal(err)
	}
	if got := g.apply(change{Kind: "delete", From: "s/d.bin"}, stageAdopt); got != stopped {
		t.Fatalf("adopt: %s", got)
	}
	if err := os.Rename(computer.path("s/d.bin"), computer.path("e.bin")); err != nil {
		t.Fatal(err)
	}
	computer.scan()
	waitFor(t, waitTimeout, "the phone takes the deletion of the old name", func() bool {
		return !exists(t, g.phone.path("s/d.bin"))
	})
	if got := g.resume(); got != refused || g.last.Reason != "changed-before-switch" {
		t.Fatalf("delete: %s %+v", got, g.last)
	}
	assertInLibrary(t, g, "s/d.bin", data)
	after, err := os.Stat(g.libPath("s/d.bin"))
	if err != nil || !after.ModTime().Equal(before.ModTime()) {
		t.Fatalf("the copy has another time: %v", err)
	}
	g.waitSettled()
	assertRestored(t, g)
	if !computer.has("e.bin") {
		t.Fatal("the computer lost the renamed file")
	}
}

// Computers replace the file twice while a delete has it in the folder. The
// trash can keeps only the last one, which is a computer's: nothing of theirs
// goes to the library as the phone's file, also after a kill.
func TestPhoneChangeComputerReplacesTwiceInTheWindow(t *testing.T) {
	for _, killed := range []bool{false, true} {
		t.Run(fmt.Sprintf("killed=%v", killed), func(t *testing.T) {
			g := newGroup(t, 1, map[string][]byte{"s/d.bin": randomData(1, 200<<10)})
			computer := g.peers[0]
			g.hold("s/d.bin")
			c := change{Kind: "delete", From: "s/d.bin"}
			if killed {
				g.applyInChild(c, stageAdopt)
			} else if got := g.apply(c, stageAdopt); got != stopped {
				t.Fatalf("adopt: %s", got)
			}
			var theirs []byte
			for i := range 2 {
				theirs = randomData(uint64(20+i), 200<<10)
				writeWithTime(t, computer.path("s/d.bin"), theirs, time.Now())
				computer.scan()
				waitFor(t, waitTimeout, "the phone pulls the computer's file", func() bool {
					got, err := os.ReadFile(g.phone.path("s/d.bin"))
					return err == nil && bytes.Equal(got, theirs)
				})
			}
			if killed {
				g.phone.kill()
				if err := bridge.RestoreMoved(g.phone.home, "[]"); err != nil {
					t.Fatal(err)
				}
				if exists(t, g.libPath("s/d.bin")) {
					t.Fatal("a computer's file is in the library before the start")
				}
				g.phone.startBridge()
			} else if got := g.resume(); got != refused || g.last.Reason != "changed-before-switch" {
				t.Fatalf("delete: %s %+v", got, g.last)
			}
			if exists(t, g.libPath("s/d.bin")) {
				t.Fatal("a computer's file is in the library as the phone's")
			}
			g.waitSettled()
			assertRestored(t, g)
			if got, err := os.ReadFile(computer.path("s/d.bin")); err != nil || !bytes.Equal(got, theirs) {
				t.Fatalf("the computer lost its file: %v", err)
			}
		})
	}
}

// The folder cannot be restored: Syncthing stops, the cancel says that it
// failed, and the file of a delete is back in the library without a new start,
// which then restores the folder.
func TestPhoneChangeRestoreFails(t *testing.T) {
	for _, tc := range []struct {
		name         string
		damage, mend func(*testing.T, *node)
	}{
		{"scan", func(t *testing.T, phone *node) {
			if err := os.RemoveAll(phone.path(".stfolder")); err != nil {
				t.Fatal(err)
			}
		}, func(t *testing.T, phone *node) {
			if err := os.Mkdir(phone.path(".stfolder"), 0o700); err != nil {
				t.Fatal(err)
			}
		}},
		{"ignores", func(t *testing.T, phone *node) {
			if err := os.Remove(phone.path(".stignore")); err != nil {
				t.Fatal(err)
			}
			if err := os.MkdirAll(phone.path(".stignore/x"), 0o700); err != nil {
				t.Fatal(err)
			}
		}, func(t *testing.T, phone *node) {
			if err := os.RemoveAll(phone.path(".stignore")); err != nil {
				t.Fatal(err)
			}
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			data := randomData(1, 200<<10)
			g := newGroup(t, 1, map[string][]byte{"d.bin": data})
			g.hold("d.bin")
			before := snapshots(t, g)
			if got := g.apply(change{Kind: "delete", From: "d.bin"}, stageAdopt); got != stopped {
				t.Fatalf("adopt: %s", got)
			}
			tc.damage(t, g.phone)
			if err := bridge.CancelChange(g.job); err == nil {
				t.Error("the cancel reports no failure")
			}
			assertInLibrary(t, g, "d.bin", data)
			waitFor(t, waitTimeout, "Syncthing stops", func() bool { return !bridge.Running() })
			tc.mend(t, g.phone)
			g.phone.stop()
			g.phone.startBridge()
			g.waitSettled()
			assertRestored(t, g)
			assertInLibrary(t, g, "d.bin", data)
			assertPeers(t, g, before, nil, nil)
		})
	}
}

// A computer's edit is still on its way when the folder goes send-only: the
// pull is cut short, and its temporary file does not stay in the folder.
func TestPhoneChangeCutsAPullShort(t *testing.T) {
	g := newGroup(t, 1, map[string][]byte{"d.bin": randomData(1, 200<<10)})
	computer := g.peers[0]
	g.hold("d.bin")
	if got := g.apply(change{Kind: "delete", From: "d.bin"}, stageAdopt); got != stopped {
		t.Fatalf("adopt: %s", got)
	}
	if err := computer.do("PATCH", "/rest/config/options", map[string]any{"maxSendKbps": 200, "limitBandwidthInLan": true}, nil); err != nil {
		t.Fatal(err)
	}
	computer.writeFile("d.bin", randomData(2, 20<<20))
	computer.scan()
	tmp := g.phone.path(".syncthing.d.bin.tmp")
	waitFor(t, waitTimeout, "the phone pulls the computer's file", func() bool { return exists(t, tmp) })
	if got := g.resume(); got != refused {
		t.Fatalf("a delete of a file that is being replaced: %s %+v", got, g.last)
	}
	assertInLibrary(t, g, "d.bin", randomData(1, 200<<10))
	assertRestored(t, g)
	if exists(t, tmp) {
		t.Fatal("the temporary file of the pull is left")
	}
}

// Names with the glob characters of ignore patterns: the change unignores
// exactly its paths, and a sibling whose name matches the unescaped pattern
// stays ignored.
func TestPhoneChangeSpecialNames(t *testing.T) {
	files := map[string][]byte{
		"[1080p] x {1}.mkv": randomData(1, 200<<10), "[1080p] y {1}.mkv": randomData(2, 200<<10),
		"a*b?.bin": randomData(3, 1000), "axbx.bin": randomData(4, 1000),
		"[dir]/f.bin": randomData(5, 1000), "d/f.bin": randomData(6, 1000),
	}
	g := newGroup(t, 2, files)
	for _, name := range []string{"[1080p] x {1}.mkv", "a*b?.bin", "[dir]/f.bin"} {
		g.hold(name)
	}
	before := snapshots(t, g)
	for _, c := range []change{
		{Kind: "delete", From: "[1080p] x {1}.mkv"},
		{Kind: "rename", From: "a*b?.bin", To: "c[1].bin"},
		{Kind: "rename", From: "[dir]/f.bin", To: "[dir]/g{2}.bin"},
	} {
		if got := g.apply(c, stageAdopt); got != stopped {
			t.Fatalf("%+v: adopt %s", c, got)
		}
		for _, sibling := range []string{"[1080p] y {1}.mkv", "axbx.bin", "d/f.bin"} {
			if f := g.phone.dbFile(sibling); f.Local.exists() && !f.Local.Ignored {
				t.Fatalf("%+v unignored %s: %+v", c, sibling, f.Local)
			}
		}
		if got := g.resume(); got != applied {
			t.Fatalf("%+v: %s", c, got)
		}
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"[1080p] x {1}.mkv", "a*b?.bin", "[dir]/f.bin"},
		map[string][]byte{"c[1].bin": files["a*b?.bin"], "[dir]/g{2}.bin": files["[dir]/f.bin"]})
	assertRestored(t, g)
}

// Syncthing announces the files of a folder with a temporary name, but never the folder itself.
// The phone lists it, deletes and moves its files, and deletes, renames and moves the folder; a
// computer deletes what was announced, so the folder can stay behind, empty.
func TestPhoneChangeFolderWithATemporaryName(t *testing.T) {
	files := map[string][]byte{
		"~syncthing~d/x.txt": randomData(1, 1000), "~syncthing~d/y.txt": randomData(2, 1000), "~syncthing~d/z.txt": randomData(3, 1000),
		".syncthing.e/sub/y.txt": randomData(4, 1000), "photos/a.bin": randomData(5, 1000), "photos/~syncthing~s/c.bin": randomData(6, 1000),
		"keep/k.txt": randomData(7, 1000),
	}
	g := newGroup(t, 2, files)
	tree, err := bridge.GlobalTree(folderID, "", -1)
	if err != nil {
		t.Fatalf("the phone cannot list the folder: %v", err)
	}
	for _, name := range []string{"~syncthing~d", "x.txt", ".syncthing.e", "~syncthing~s", "c.bin", "k.txt"} {
		if !strings.Contains(tree, `"name":"`+name+`"`) {
			t.Errorf("the list lacks %s: %s", name, tree)
		}
	}
	for name := range files {
		g.hold(name)
	}
	before := snapshots(t, g)
	for _, c := range []change{
		{Kind: "delete", From: "~syncthing~d/x.txt"},
		{Kind: "rename", From: "~syncthing~d/y.txt", To: "keep/y.txt"},
		{Kind: "delete", From: "~syncthing~d", Directory: true, Files: []string{"z.txt"}},
		{Kind: "rename", From: ".syncthing.e", To: "plain", Directory: true, Files: []string{"sub/y.txt"}, Dirs: []string{"sub"}},
		{Kind: "rename", From: "photos", To: "moved", Directory: true, Files: []string{"a.bin", "~syncthing~s/c.bin"}, Dirs: []string{"~syncthing~s"}},
	} {
		if got := g.apply(c, stageAll); got != applied || len(g.last.KeptDirs) != 0 {
			t.Fatalf("%+v: %s %+v", c, got, g.last)
		}
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"~syncthing~d/x.txt", "~syncthing~d/y.txt", "~syncthing~d/z.txt", ".syncthing.e/sub/y.txt", "photos/a.bin", "photos/~syncthing~s/c.bin"},
		map[string][]byte{"keep/y.txt": files["~syncthing~d/y.txt"], "plain/sub/y.txt": files[".syncthing.e/sub/y.txt"],
			"moved/a.bin": files["photos/a.bin"], "moved/~syncthing~s/c.bin": files["photos/~syncthing~s/c.bin"]})
	for _, p := range g.peers {
		if !isDir(p, "~syncthing~d") || !isDir(p, ".syncthing.e") || isDir(p, "photos") {
			t.Errorf("%s: not exactly the folders that were announced are deleted", p.name)
		}
	}
	assertRestored(t, g)
	assertNoDirs(t, g.phone)
}

// Invalid changes fail at once and leave the folder as it was.
func TestPhoneChangeRejectsInvalid(t *testing.T) {
	g := newGroup(t, 1, map[string][]byte{"a.bin": randomData(1, 1000)})
	g.hold("a.bin")
	outside := filepath.Join(t.TempDir(), "x.bin")
	writeWithTime(t, outside, []byte("x"), time.Now())
	for name, body := range map[string]string{
		"no kind":        `{"from":"a.bin","source":"` + g.libPath("a.bin") + `"}`,
		"rename to self": `{"kind":"rename","from":"a.bin","to":"a.bin","source":"` + g.libPath("a.bin") + `"}`,
		"dot dot":        `{"kind":"new","to":"../x.bin","source":"` + g.libPath("a.bin") + `"}`,
		"syncthing file": `{"kind":"new","to":".stignore","source":"` + g.libPath("a.bin") + `"}`,
		"missing source": `{"kind":"new","to":"b.bin","source":"` + g.libPath("nope.bin") + `"}`,
		// Syncthing splits .stignore at newlines and trims each line.
		"newline in an old name":        `{"kind":"delete","from":"x\n!/a.bin","source":"` + g.libPath("a.bin") + `"}`,
		"newline in a new name":         `{"kind":"rename","from":"a.bin","to":"x\n!/b.bin","source":"` + g.libPath("a.bin") + `"}`,
		"control character":             `{"kind":"new","to":"b\u0001.bin","source":"` + g.libPath("a.bin") + `"}`,
		"trailing space in an old name": `{"kind":"delete","from":"a.bin ","source":"` + g.libPath("a.bin") + `"}`,
		"leading space in a new name":   `{"kind":"new","to":" b.bin","source":"` + g.libPath("a.bin") + `"}`,
		"decomposed new name":           `{"kind":"new","to":"cafe\u0301.bin","source":"` + g.libPath("a.bin") + `"}`,
		"rename to a decomposed name":   `{"kind":"rename","from":"a.bin","to":"cafe\u0301.bin","source":"` + g.libPath("a.bin") + `"}`,
		"temporary new name":            `{"kind":"new","to":"d/~syncthing~b.bin","source":"` + g.libPath("a.bin") + `"}`,
		"rename to a temporary name":    `{"kind":"rename","from":"a.bin","to":".syncthing.b.bin","source":"` + g.libPath("a.bin") + `"}`,
		"folder to a temporary name": `{"kind":"rename","from":"d","to":"~syncthing~d","directory":true,"files":[{"name":"a.bin","source":"` +
			g.libPath("a.bin") + `"}]}`,
		"source outside": `{"kind":"new","to":"b.bin","source":"` + outside + `"}`,
	} {
		if _, err := bridge.StartChange(folderID, body); err == nil {
			t.Errorf("%s: started", name)
		}
	}
	assertRestored(t, g)
}

// A cancel at any stage restores the folder; running the change again
// completes it, also when the computers already had part of it. A cancel
// after the confirmation leaves the change applied.
func TestPhoneChangeCancel(t *testing.T) {
	files := map[string][]byte{}
	stages := []stage{stageAdopt, stageSendOnly, stageDisk, stageScan, stageConfirm, stageRestore}
	for i, s := range stages {
		files["c/"+string(s)+".bin"] = randomData(uint64(10+i), 200<<10)
		files["d/"+string(s)+".bin"] = randomData(uint64(20+i), 200<<10)
	}
	g := newGroup(t, 2, files)
	defer g.useT(t)
	var changes []change
	for _, s := range stages {
		changes = append(changes, change{Kind: "rename", From: "c/" + string(s) + ".bin", To: "moved/" + string(s) + ".bin"},
			change{Kind: "delete", From: "d/" + string(s) + ".bin"})
	}
	for i, c := range changes {
		s := stages[i/2]
		t.Run(c.Kind+" "+string(s), func(t *testing.T) {
			g.useT(t)
			g.hold(c.From)
			before := snapshots(t, g)
			added := map[string][]byte{}
			if c.To != "" {
				added[c.To] = files[c.From]
			}
			if got := g.apply(c, s); got != stopped {
				t.Fatalf("hold: %s", got)
			}
			if c.Kind == "delete" && s == stageAdopt {
				// The app can prune the directory of the library that the file left empty.
				if err := os.Remove(filepath.Dir(g.libPath(c.From))); err != nil {
					t.Fatal(err)
				}
			}
			// Once a computer has the change, it is applied: a cancel only
			// ends it sooner.
			want := cancelled
			switch s {
			case stageScan:
				waitFor(t, waitTimeout, "the phone sees that the computers have the change", func() bool {
					for _, p := range g.peers {
						for _, path := range c.paths() {
							if !slices.ContainsFunc(g.phone.dbFile(path).Availability, func(a dbAvailability) bool {
								return a.ID == p.id.String() && !a.FromTemporary
							}) {
								return false
							}
						}
					}
					return true
				})
				want = applied
			case stageConfirm, stageRestore:
				want = applied
			}
			if got := g.cancel(); got != want {
				t.Fatalf("cancel: %s %+v", got, g.last)
			}
			assertRestored(t, g)
			g.waitSettled()
			if want == cancelled {
				assertInLibrary(t, g, c.From, files[c.From])
				if s != stageDisk {
					assertPeers(t, g, before, nil, nil)
				}
				if got := g.apply(c, stageAll); got != applied {
					t.Fatalf("run again: %s %+v", got, g.last)
				}
			}
			g.waitSettled()
			assertPeers(t, g, before, []string{c.From}, added)
			assertRestored(t, g)
		})
	}
}

// A rename without room for its copy says how much it needs, leaves everything
// as it was, and goes through once there is room.
func TestPhoneChangeWithoutSpace(t *testing.T) {
	files := map[string][]byte{"a.bin": randomData(20, 200<<10)}
	g := newGroup(t, 1, files)
	g.hold("a.bin")
	before := snapshots(t, g)
	size := int64(len(files["a.bin"]))
	t.Cleanup(func() { bridge.SetFreeSpaceForTest(-1) })

	c := change{Kind: "rename", From: "a.bin", To: "b.bin"}
	for _, free := range []int64{0, size + changeReserve - 1} {
		bridge.SetFreeSpaceForTest(free)
		if got := g.apply(c, stageAll); got != failed || g.last.SpaceNeeded <= free || g.last.SpaceFree != free {
			t.Fatalf("without space: %s %+v", got, g.last)
		}
		assertRestored(t, g)
		assertPeers(t, g, before, nil, nil)
	}

	bridge.SetFreeSpaceForTest(size + changeReserve)
	if got := g.apply(c, stageAll); got != applied {
		t.Fatalf("with space: %s %+v", got, g.last)
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"a.bin"}, map[string][]byte{"b.bin": files["a.bin"]})
	assertRestored(t, g)
}

// changeReserve is the bridge's: what a change leaves free for Syncthing.
const changeReserve = 4 << 20

// Below what Syncthing's scan and database need a delete is refused before
// anything moves, and Syncthing runs on.
func TestPhoneChangeDeleteWithoutTheReserve(t *testing.T) {
	data := randomData(20, 200<<10)
	g := newGroup(t, 1, map[string][]byte{"a.bin": data})
	g.hold("a.bin")
	before := snapshots(t, g)
	t.Cleanup(func() { bridge.SetFreeSpaceForTest(-1) })
	bridge.SetFreeSpaceForTest(changeReserve - 1)
	// Held after adopt if the file got that far.
	if got := g.apply(change{Kind: "delete", From: "a.bin"}, stageAdopt); got != failed || g.last.Reason != "no-space" ||
		g.last.SpaceNeeded != changeReserve || g.last.SpaceFree != changeReserve-1 {
		t.Fatalf("delete: %s %+v", got, g.last)
	}
	if !bridge.Running() {
		t.Fatal("Syncthing stopped")
	}
	assertInLibrary(t, g, "a.bin", data)
	assertRestored(t, g)
	assertPeers(t, g, before, nil, nil)
}

// A delete needs no room for its files: a file and a folder go everywhere from a full phone.
// Whoever has the file open reads on, since it is moved and never copied.
func TestPhoneChangeDeleteOnAFullPhone(t *testing.T) {
	files := map[string][]byte{"a.bin": randomData(20, 200<<10), "dir/b.bin": randomData(21, 200<<10), "dir/sub/c.bin": randomData(22, 200<<10)}
	g := newGroup(t, 1, files)
	for name := range files {
		g.hold(name)
	}
	before := snapshots(t, g)
	t.Cleanup(func() { bridge.SetFreeSpaceForTest(-1) })
	bridge.SetFreeSpaceForTest(changeReserve)
	reader, err := os.Open(g.libPath("a.bin"))
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	for _, c := range []change{
		{Kind: "delete", From: "a.bin"},
		{Kind: "delete", From: "dir", Directory: true, Files: []string{"b.bin", "sub/c.bin"}, Dirs: []string{"sub"}},
	} {
		if got := g.apply(c, stageAll); got != applied {
			t.Fatalf("%+v: %s %+v", c, got, g.last)
		}
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"a.bin", "dir/b.bin", "dir/sub/c.bin"}, nil)
	assertRestored(t, g)
	if got, err := io.ReadAll(reader); err != nil || !bytes.Equal(got, files["a.bin"]) {
		t.Fatalf("a file opened before the delete reads %d bytes: %v", len(got), err)
	}
}

// A delete of an outdated copy is refused before the file leaves the library.
func TestPhoneChangeDeleteOfAnOutdatedCopy(t *testing.T) {
	files := map[string][]byte{"a.bin": randomData(20, 200<<10)}
	g := newGroup(t, 1, files)
	old := randomData(30, 200<<10)
	writeWithTime(t, g.libPath("a.bin"), old, time.Now().Add(-time.Hour))
	before := snapshots(t, g)
	// Held after adopt if the file got that far.
	if got := g.apply(change{Kind: "delete", From: "a.bin"}, stageAdopt); got != refused || g.last.Reason != "not-adopted" {
		t.Fatalf("delete: %s %+v", got, g.last)
	}
	assertInLibrary(t, g, "a.bin", old)
	g.waitSettled()
	assertPeers(t, g, before, nil, nil)
	assertRestored(t, g)
}

// The phone renames a file while a computer creates a newer file at the new
// name. The computer's file keeps the name, and the deletion of the old name
// reaches the computers, so the bridge reports which paths are the phone's;
// the app then sends its copy under a conflict name, and no content is lost.
func TestPhoneChangeRenameLosesItsName(t *testing.T) {
	files := map[string][]byte{"r.bin": randomData(1, 200<<10)}
	g := newGroup(t, 2, files)
	computer := g.peers[0]
	g.hold("r.bin")
	c := change{Kind: "rename", From: "r.bin", To: "taken.bin"}
	if got := g.apply(c, stageDisk); got != stopped {
		t.Fatalf("disk: %s", got)
	}
	theirs := randomData(2, 100<<10)
	writeWithTime(t, computer.path("taken.bin"), theirs, time.Now().Add(time.Hour))
	computer.scan()
	waitFor(t, waitTimeout, "the phone sees the computer's file", func() bool {
		return g.phone.dbFile("taken.bin").Global.ModifiedBy == computer.id.Short().String()
	})
	if got := g.resume(); got != superseded || g.last.Partial || !slices.Equal(g.last.Mine, []string{"r.bin"}) {
		t.Fatalf("change %s %+v", got, g.last)
	}
	g.waitSettled()
	for _, p := range g.peers {
		if p.has("r.bin") {
			t.Fatalf("%s kept r.bin", p.name)
		}
	}
	// As the app does: the phone's copy goes under a conflict name.
	name := fmt.Sprintf("taken.sync-conflict-%s-%s.bin", time.Now().Format("20060102-150405"), g.phone.id.Short())
	if got := g.apply(change{Kind: "rename", From: "r.bin", To: name}, stageAll); got != applied {
		t.Fatalf("conflict name %s %+v", got, g.last)
	}
	g.waitSettled()
	for _, p := range g.peers {
		for path, want := range map[string][]byte{"taken.bin": theirs, name: files["r.bin"]} {
			got, err := os.ReadFile(p.path(path))
			if err != nil || !bytes.Equal(got, want) {
				t.Errorf("%s: %s does not hold the expected content (%v)", p.name, path, err)
			}
		}
	}
	assertRestored(t, g)
}

// The same race, but the attempt that deleted the old name everywhere is
// cancelled before the phone records its result: the retry is refused at the
// new name, still names the old name as the phone's, and the app sends the
// phone's copy again under a conflict name.
func TestPhoneChangeRenameRetryAfterItsNameWasTaken(t *testing.T) {
	files := map[string][]byte{"r.bin": randomData(3, 200<<10)}
	g := newGroup(t, 2, files)
	computer := g.peers[0]
	g.hold("r.bin")
	c := change{Kind: "rename", From: "r.bin", To: "taken.bin"}
	if got := g.apply(c, stageScan); got != stopped {
		t.Fatalf("scan: %s", got)
	}
	theirs := randomData(4, 100<<10)
	writeWithTime(t, computer.path("taken.bin"), theirs, time.Now().Add(time.Hour))
	computer.scan()
	waitFor(t, waitTimeout, "the computer has the deletion and the phone its file", func() bool {
		old := g.phone.dbFile("r.bin")
		return old.Global.Deleted && slices.ContainsFunc(old.Availability, func(a dbAvailability) bool {
			return a.ID == computer.id.String() && !a.FromTemporary
		}) && g.phone.dbFile("taken.bin").Global.ModifiedBy == computer.id.Short().String()
	})
	if got := g.cancel(); got != cancelled {
		t.Fatalf("cancel: %s %+v", got, g.last)
	}
	if got := g.apply(c, stageAll); got != refused || !slices.Equal(g.last.Mine, []string{"r.bin"}) {
		t.Fatalf("retry: %s %+v; r.bin %+v", got, g.last, g.phone.dbFile("r.bin"))
	}
	name := fmt.Sprintf("taken.sync-conflict-%s-%s.bin", time.Now().Format("20060102-150405"), g.phone.id.Short())
	if got := g.apply(change{Kind: "rename", From: "r.bin", To: name}, stageAll); got != applied {
		t.Fatalf("conflict name %s %+v", got, g.last)
	}
	g.waitSettled()
	for _, p := range g.peers {
		for path, want := range map[string][]byte{"taken.bin": theirs, name: files["r.bin"]} {
			got, err := os.ReadFile(p.path(path))
			if err != nil || !bytes.Equal(got, want) {
				t.Errorf("%s: %s does not hold the expected content (%v)", p.name, path, err)
			}
		}
	}
	assertRestored(t, g)
}

// A new file, or a rename's new name, at a name whose deletion is newer than
// the file: the phone's file takes the name, whether or not the phone had
// recorded the deletion before the change.
func TestPhoneChangeOnADeletedName(t *testing.T) {
	files := map[string][]byte{
		"gone-new.bin": randomData(1, 1000), "gone-renamed.bin": randomData(2, 1000),
		"mine.bin": randomData(3, 1000), "source.bin": randomData(4, 100<<10),
	}
	g := newGroup(t, 2, files)
	defer g.useT(t)
	computer := g.peers[0]
	g.hold("mine.bin")
	g.hold("source.bin")
	old := time.Now().Add(-time.Hour)
	// Deleted on a computer: the phone never held these names.
	for _, name := range []string{"gone-new.bin", "gone-renamed.bin"} {
		if err := os.Remove(computer.path(name)); err != nil {
			t.Fatal(err)
		}
	}
	computer.scan()
	// Deleted from the phone: the phone recorded the deletion itself.
	if got := g.apply(change{Kind: "delete", From: "mine.bin"}, stageAll); got != applied {
		t.Fatalf("delete %s", got)
	}
	g.waitSettled()
	for _, name := range []string{"gone-new.bin", "gone-renamed.bin", "mine.bin"} {
		if global := g.phone.dbFile(name).Global; !global.Deleted || !global.Modified.After(old) {
			t.Fatalf("%s is not a newer deletion: %+v", name, global)
		}
	}
	for i, c := range []change{
		{Kind: "new", To: "gone-new.bin"},
		{Kind: "rename", From: "source.bin", To: "gone-renamed.bin"},
		{Kind: "new", To: "mine.bin"},
	} {
		t.Run(c.Kind+" "+c.To, func(t *testing.T) {
			g.useT(t)
			data := files["source.bin"]
			if c.Kind == "new" {
				data = randomData(uint64(10+i), 50<<10)
				writeWithTime(t, g.libPath(c.To), data, old)
			} else {
				if err := os.Chtimes(g.libPath(c.From), old, old); err != nil {
					t.Fatal(err)
				}
				// The computers' copy carries the same time, as a download leaves it.
				for _, p := range g.peers {
					if err := os.Chtimes(p.path(c.From), old, old); err != nil {
						t.Fatal(err)
					}
				}
				computer.scan()
				waitFor(t, waitTimeout, "the phone sees the time", func() bool {
					return g.phone.dbFile(c.From).Global.Modified.Equal(old.Truncate(time.Second)) ||
						g.phone.dbFile(c.From).Global.Modified.Equal(old)
				})
			}
			if got := g.apply(c, stageAll); got != applied {
				t.Fatalf("change %s %+v", got, g.last)
			}
			g.waitSettled()
			for _, p := range g.peers {
				got, err := os.ReadFile(p.path(c.To))
				if err != nil || !bytes.Equal(got, data) {
					t.Errorf("%s: %s does not hold the phone's file (%v)", p.name, c.To, err)
				}
				if copies := conflictCopies(t, p, c.To); len(copies) != 0 {
					t.Errorf("%s: %d conflict copies of %s", p.name, len(copies), c.To)
				}
			}
			assertRestored(t, g)
		})
	}
}

// isDir reports whether name is a directory in n's folder.
func isDir(n *node, name string) bool {
	info, err := os.Lstat(n.path(name))
	return err == nil && info.IsDir()
}

// assertNoDirs checks that the phone's Syncthing folder holds no directory
// but Syncthing's own after a change.
func assertNoDirs(t *testing.T, n *node) {
	t.Helper()
	entries, err := os.ReadDir(n.dir)
	if err != nil {
		t.Fatal(err)
	}
	for _, e := range entries {
		if e.IsDir() && e.Name() != ".stfolder" {
			t.Fatalf("phone folder holds directory %s", e.Name())
		}
	}
}

// folderGroup shares a folder with a nested and an empty subdirectory, beside
// a directory and a file the changes leave alone.
func folderGroup(t *testing.T) (*group, map[string][]byte) {
	t.Helper()
	files := map[string][]byte{
		"photos/a.bin": randomData(1, 300<<10), "photos/sub/b.bin": randomData(2, 300<<10),
		"archive/keep.bin": randomData(3, 1000), "other.bin": randomData(4, 1000),
	}
	g := newGroup(t, 2, files)
	if err := os.MkdirAll(g.peers[0].path("photos/empty"), 0o755); err != nil {
		t.Fatal(err)
	}
	g.peers[0].scan()
	g.waitSettled()
	for _, name := range []string{"photos/a.bin", "photos/sub/b.bin"} {
		g.hold(name)
	}
	return g, files
}

// A folder moved into another directory and then deleted from the phone:
// the computers move their own files, with the empty subdirectory, and then
// delete them with every directory; nothing else in their folders changes.
func TestPhoneChangeFolder(t *testing.T) {
	g, files := folderGroup(t)
	before := snapshots(t, g)
	move := change{Kind: "rename", From: "photos", To: "archive/photos", Directory: true,
		Files: []string{"a.bin", "sub/b.bin"}, Dirs: []string{"sub", "empty"}}
	if got := g.apply(move, stageAll); got != applied {
		t.Fatalf("move: %s %+v", got, g.last)
	}
	if len(g.last.Results) != 2 {
		t.Fatalf("results %+v", g.last.Results)
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"photos/a.bin", "photos/sub/b.bin"},
		map[string][]byte{"archive/photos/a.bin": files["photos/a.bin"], "archive/photos/sub/b.bin": files["photos/sub/b.bin"]})
	for i, p := range g.peers {
		now := snapshot(t, p)
		for _, name := range []string{"a.bin", "sub/b.bin"} {
			if now["archive/photos/"+name].inode != before[i]["photos/"+name].inode {
				t.Errorf("%s: photos/%s was not moved", p.name, name)
			}
		}
		if p.has("photos") || !isDir(p, "archive/photos/empty") {
			t.Errorf("%s: directories not moved", p.name)
		}
	}
	assertRestored(t, g)
	assertNoDirs(t, g.phone)

	before = snapshots(t, g)
	del := change{Kind: "delete", From: "archive/photos", Directory: true,
		Files: []string{"a.bin", "sub/b.bin"}, Dirs: []string{"sub", "empty"}}
	if got := g.apply(del, stageAll); got != applied {
		t.Fatalf("delete: %s %+v", got, g.last)
	}
	if len(g.last.KeptDirs) != 0 {
		t.Fatalf("kept %v", g.last.KeptDirs)
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"archive/photos/a.bin", "archive/photos/sub/b.bin"}, nil)
	for _, p := range g.peers {
		if p.has("archive/photos") || !p.has("archive/keep.bin") {
			t.Errorf("%s: archive/photos not deleted alone", p.name)
		}
	}
	assertRestored(t, g)
	assertNoDirs(t, g.phone)
}

// A file a computer added to the folder refuses the folder's change, which
// then changes nothing on the computers.
func TestPhoneChangeFolderChanged(t *testing.T) {
	g, _ := folderGroup(t)
	g.peers[1].writeFile("photos/new.bin", randomData(5, 1000))
	g.peers[1].scan()
	g.waitSettled()
	before := snapshots(t, g)
	del := change{Kind: "delete", From: "photos", Directory: true,
		Files: []string{"a.bin", "sub/b.bin"}, Dirs: []string{"sub", "empty"}}
	if got := g.apply(del, stageAll); got != refused || g.last.Reason != "folder-changed" {
		t.Fatalf("delete: %s %+v", got, g.last)
	}
	g.waitSettled()
	assertPeers(t, g, before, nil, nil)
	for _, p := range g.peers {
		if !isDir(p, "photos/empty") {
			t.Errorf("%s lost photos/empty", p.name)
		}
	}
	assertRestored(t, g)
	assertNoDirs(t, g.phone)

	// A move onto a directory a computer has under another case.
	if err := os.Remove(g.peers[1].path("photos/new.bin")); err != nil {
		t.Fatal(err)
	}
	g.peers[1].writeFile("archive/pictures/c.bin", randomData(6, 1000))
	g.peers[1].scan()
	g.waitSettled()
	before = snapshots(t, g)
	move := change{Kind: "rename", From: "photos", To: "archive/Pictures", Directory: true,
		Files: []string{"a.bin", "sub/b.bin"}, Dirs: []string{"sub", "empty"}}
	if got := g.apply(move, stageAll); got != refused || g.last.Reason != "folder-changed" {
		t.Fatalf("move: %s %+v", got, g.last)
	}
	g.waitSettled()
	assertPeers(t, g, before, nil, nil)
	assertRestored(t, g)
}

// A kill once the folder's copies are renamed on disk, and once both
// computers have the change: the next start removes the copies and their
// directories, and the change run again completes it.
func TestPhoneChangeFolderKill(t *testing.T) {
	defer setCloseTimeout(time.Second)()
	g, files := folderGroup(t)
	defer g.useT(t)
	from := "photos"
	for i, hold := range []stage{stageDisk, stageConfirm} {
		to := fmt.Sprintf("moved%d", i)
		c := change{Kind: "rename", From: from, To: to, Directory: true,
			Files: []string{"a.bin", "sub/b.bin"}, Dirs: []string{"sub", "empty"}}
		t.Run(string(hold), func(t *testing.T) {
			g.useT(t)
			before := snapshots(t, g)
			g.applyInChild(c, hold)
			if hold == stageConfirm {
				g.waitSettled()
			}
			g.phone.kill()
			removed := []string{from + "/a.bin", from + "/sub/b.bin"}
			added := map[string][]byte{to + "/a.bin": files["photos/a.bin"], to + "/sub/b.bin": files["photos/sub/b.bin"]}
			assertCutOff(t, g, before, removed, added)
			g.phone.startBridge()
			assertOnlyIgnore(t, g.phone)
			assertNoDirs(t, g.phone)
			g.waitSettled()
			if got := g.apply(c, stageAll); got != applied {
				t.Fatalf("run again: %s %+v", got, g.last)
			}
			g.waitSettled()
			assertPeers(t, g, before, removed, added)
			for _, p := range g.peers {
				if p.has(from) || !isDir(p, to+"/empty") {
					t.Errorf("%s: directories not moved", p.name)
				}
			}
			assertRestored(t, g)
		})
		from = to
	}
}

// A kill while a folder's delete has some or all of its files in the folder:
// they are in the library again before Syncthing starts, and the change run
// again deletes them everywhere.
func TestPhoneChangeFolderDeleteKill(t *testing.T) {
	defer setCloseTimeout(time.Second)()
	files := map[string][]byte{}
	holds := map[string]stage{"some": stageAdopt, "adopt": stageAdopt, "switch": stageSendOnly, "disk": stageDisk}
	for i, name := range []string{"some", "adopt", "switch", "disk"} {
		files[name+"/a.bin"] = randomData(uint64(10+i), 200<<10)
		files[name+"/sub/b.bin"] = randomData(uint64(20+i), 200<<10)
	}
	g := newGroup(t, 2, files)
	defer g.useT(t)
	for name := range files {
		g.hold(name)
	}
	for name, hold := range holds {
		t.Run(name, func(t *testing.T) {
			g.useT(t)
			c := change{Kind: "delete", From: name, Directory: true, Files: []string{"a.bin", "sub/b.bin"}, Dirs: []string{"sub"}}
			removed := []string{name + "/a.bin", name + "/sub/b.bin"}
			before := snapshots(t, g)
			g.applyInChild(c, hold)
			g.phone.kill()
			assertCutOff(t, g, before, removed, nil)
			if name == "some" {
				// As a kill before the last rename leaves it.
				if err := os.Rename(g.phone.path(removed[1]), g.libPath(removed[1])); err != nil {
					t.Fatal(err)
				}
			}
			assertMovedBack(t, g, files, removed...)
			g.phone.startBridge()
			assertOnlyIgnore(t, g.phone)
			assertNoDirs(t, g.phone)
			g.waitSettled()
			if got := g.apply(c, stageAll); got != applied {
				t.Fatalf("run again: %s %+v", got, g.last)
			}
			g.waitSettled()
			assertPeers(t, g, before, removed, nil)
			assertRestored(t, g)
		})
	}
}

// Release 0.8.0 copied the file of a delete and of a rename. Its journal ends
// with the copy gone and the library untouched.
func TestPhoneChangeJournalOfRelease080(t *testing.T) {
	data := randomData(1, 1000)
	g := newGroup(t, 1, map[string][]byte{"d/a.bin": data})
	g.hold("d/a.bin")
	before := snapshots(t, g)
	for _, journal := range []string{
		`"kind":"delete","from":"d/a.bin","paths":["d/a.bin"]`,
		`"kind":"rename","from":"d/a.bin","to":"d/b.bin","paths":["d/a.bin","d/b.bin"]`,
	} {
		g.phone.stop()
		copyWithTime(t, g.libPath("d/a.bin"), g.phone.path("d/a.bin"))
		writeAtomic(t, g.journalPath(), []byte(`{"version":1,"id":"x","folder":"`+folderID+`",`+journal+`,"dirs":["d"]}`))
		if err := bridge.RestoreMoved(g.phone.home, "[]"); err != nil {
			t.Fatal(err)
		}
		g.phone.startBridge()
		assertInLibrary(t, g, "d/a.bin", data)
		assertOnlyIgnore(t, g.phone)
		g.waitSettled()
		assertRestored(t, g)
	}
	assertPeers(t, g, before, nil, nil)
}

// With a journal nobody can read, the app's queue says where the file of a
// delete is: it comes back at the next process start. Syncthing still does not
// run the folder in an unknown state.
func TestPhoneChangeUnreadableJournalWithAMovedFile(t *testing.T) {
	data := randomData(1, 1000)
	g := newGroup(t, 1, map[string][]byte{"d/a.bin": data})
	// The app's record of the file is the index entry that it was downloaded with.
	var info bridgeFileInfo
	if err := json.Unmarshal([]byte(must(bridge.FileInfo(folderID, "d/a.bin"))), &info); err != nil {
		t.Fatal(err)
	}
	g.phone.stop()
	queued := fmt.Sprintf(`[{"dir":"folder","moved":[{"path":"d/a.bin","source":"library/d/a.bin","size":%d,"time":%d,"blocksHash":%q}]}]`,
		info.Size, info.ModTime.UnixNano(), info.BlocksHash)
	unknown := `[{"dir":"folder","moved":[{"path":"d/a.bin","source":"library/d/a.bin"}]}]`
	for _, journal := range []string{"{", `{"version":3,"folder":"x"}`} {
		writeWithTime(t, g.phone.path("d/a.bin"), data, time.Now())
		writeAtomic(t, g.journalPath(), []byte(journal))
		if err := bridge.Start(g.phone.home, g.phone.bridgeNetwork(), ""); err == nil {
			_ = bridge.Stop()
			t.Fatalf("started with the journal %q", journal)
		}
		if !exists(t, g.phone.path("d/a.bin")) {
			t.Fatal("the start touched the file")
		}
		if err := bridge.RestoreMoved(g.phone.home, unknown); err == nil || exists(t, g.libPath("d/a.bin")) {
			t.Fatalf("a file of unknown content went back: %v", err)
		}
		if err := bridge.RestoreMoved(g.phone.home, queued); err == nil {
			t.Fatalf("no error for the journal %q", journal)
		}
		assertInLibrary(t, g, "d/a.bin", data)
		if err := os.Remove(g.libPath("d/a.bin")); err != nil {
			t.Fatal(err)
		}
	}
	// Nothing outside the app's directory, and nothing over a file of the library.
	writeWithTime(t, g.libPath("d/a.bin"), data, time.Now())
	writeWithTime(t, g.phone.path("d/a.bin"), []byte("copy"), time.Now())
	outside := strings.Replace(queued, "library/d/a.bin", "../a.bin", 1)
	for _, q := range []string{queued, outside} {
		if err := bridge.RestoreMoved(g.phone.home, q); err == nil {
			t.Fatal("no error for an unreadable journal")
		}
		if got := must(os.ReadFile(g.libPath("d/a.bin"))); !bytes.Equal(got, data) || !exists(t, g.phone.path("d/a.bin")) {
			t.Fatalf("moved with the queue %s", q)
		}
	}
}

// A large folder takes several index messages. The phone is killed right
// after its scan, while they are on their way, and never comes back: every
// file is still on every computer, under its old or its new name.
func TestPhoneChangeLargeFolderCutOff(t *testing.T) {
	const count = 1200
	files := map[string][]byte{"other.bin": randomData(1, 1000)}
	var names []string
	for i := range count {
		name := fmt.Sprintf("%04d.bin", i)
		names = append(names, name)
		files["photos/"+name] = fmt.Appendf(nil, "file %d", i)
	}
	g := newGroup(t, 2, files)
	for _, name := range names {
		g.hold("photos/" + name)
	}
	g.applyInChild(change{Kind: "rename", From: "photos", To: "moved", Directory: true, Files: names}, stageScan)
	g.phone.kill()

	var last map[string][32]byte
	var since time.Time
	waitFor(t, waitTimeout, "the computers to come to rest", func() bool {
		all := map[string][32]byte{}
		for _, p := range g.peers {
			now, ok := contents(p)
			if !ok || !p.synced() && len(now) == 0 {
				return false
			}
			for name, sum := range now {
				all[p.name+"/"+name] = sum
			}
		}
		if !maps.Equal(all, last) {
			last, since = all, time.Now()
		}
		return time.Since(since) > 2*cutOffQuiet
	})
	for _, p := range g.peers {
		old, moved := 0, 0
		now, _ := contents(p)
		for name, data := range files {
			sum := sha256.Sum256(data)
			if now[name] == sum {
				old++
			} else if now["moved/"+strings.TrimPrefix(name, "photos/")] == sum {
				moved++
			} else {
				t.Errorf("%s lost %s", p.name, name)
			}
		}
		result(t, "%s: %d files under the old name, %d only under the new one", p.name, old, moved)
	}
}

// A computer keeps a directory that holds a file it ignores: the folder's
// files are deleted, and the change ends a little later naming the
// directory it kept.
func TestPhoneChangeFolderKeptByAnIgnoredFile(t *testing.T) {
	files := map[string][]byte{"photos/a.bin": randomData(1, 1000)}
	g := newGroup(t, 1, files)
	pc := g.peers[0]
	if err := pc.do("POST", "/rest/db/ignores?folder="+folderID, map[string][]string{"ignore": {"thumbs.db"}}, nil); err != nil {
		t.Fatal(err)
	}
	pc.writeFile("photos/thumbs.db", randomData(2, 100))
	pc.scan()
	g.waitSettled()
	g.hold("photos/a.bin")
	del := change{Kind: "delete", From: "photos", Directory: true, Files: []string{"a.bin"}}
	if got := g.apply(del, stageAll); got != applied || !slices.Equal(g.last.KeptDirs, []string{"photos"}) {
		t.Fatalf("delete: %s %+v", got, g.last)
	}
	if pc.has("photos/a.bin") || !pc.has("photos/thumbs.db") {
		t.Fatal("the computer did not delete exactly the folder's file")
	}
	assertRestored(t, g)
}
