//go:build noassets

package engine

// Changes made on the phone. The phone's Syncthing folder stays receive-only
// with the ignore set "*"; the files the user keeps live in the app's library
// outside it. For one change the app holds every transfer, places copies of
// the affected files in the folder, unignores exactly the changed paths and
// their parent directories and scans while still receive-only, so the copies
// take the global versions. It then switches the folder to send-only,
// applies the change on disk, scans those paths, waits until the computers
// have the result and restores receive-only and "*". A journal in the engine
// home names the change, so the next start restores receive-only and "*"
// before Syncthing runs and then finishes or rolls the change back. These
// helpers play the app's part over REST.

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
)

// group is a phone and computers sharing folderID. The computers share it
// with each other too, as a user's computers do.
type group struct {
	t       *testing.T
	phone   *node
	peers   []*node
	library string // the app's own copies, outside the Syncthing folder
	// adopted holds, per path of the running change, the local version the
	// receive-only scan gave a held copy; nil for a path that was not held.
	adopted map[string][]string
}

type phoneMode int

const (
	phoneInProcess phoneMode = iota
	phoneSubprocess
	phoneBridge
)

// newGroup starts the computers with files on the first one, then the phone
// the way the app accepts a folder (receive-only, paused, "*", unpaused),
// and waits until every device has every other device's index.
func newGroup(t *testing.T, peers int, mode phoneMode, files map[string][]byte, tweaks ...func(*config.FolderConfiguration)) *group {
	t.Helper()
	g := &group{t: t, phone: newNode(t, "phone"), library: t.TempDir()}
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

	for _, p := range g.peers {
		p.startSubprocess()
	}
	g.peers[0].scan()
	switch mode {
	case phoneInProcess:
		g.phone.startInProcess()
	case phoneSubprocess:
		g.phone.startSubprocess()
	case phoneBridge:
		g.phone.startBridge()
	}
	g.phone.setIgnoreAll()
	g.phone.patchFolder(map[string]any{"paused": false})
	g.waitSettled()
	return g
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

func (e dbEntry) liveDir() bool {
	return e.exists() && !e.Deleted && !e.Invalid && strings.HasSuffix(e.Type, "DIRECTORY")
}

// ancestors returns the parent directories of a folder-relative path,
// outermost first.
func ancestors(name string) []string {
	var out []string
	for d := path.Dir(name); d != "."; d = path.Dir(d) {
		out = append([]string{d}, out...)
	}
	return out
}

// live is a valid, present regular file.
func (e dbEntry) live() bool {
	return e.exists() && !e.Deleted && !e.Invalid && strings.HasSuffix(e.Type, "FILE")
}

type dbFile struct {
	Global       dbEntry `json:"global"`
	Local        dbEntry `json:"local"`
	Availability []struct {
		ID            string `json:"id"`
		FromTemporary bool   `json:"fromTemporary"`
	} `json:"availability"`
}

func (f dbFile) availableOn(n *node) bool {
	for _, a := range f.Availability {
		if a.ID == n.id.String() && !a.FromTemporary {
			return true
		}
	}
	return false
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

func (n *node) setIgnores(lines []string) {
	n.t.Helper()
	if err := n.do("POST", "/rest/db/ignores?folder="+folderID, map[string][]string{"ignore": lines}, nil); err != nil {
		n.t.Fatalf("%s: %v", n.name, err)
	}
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

// scanPaths scans exactly the given folder-relative paths.
func (n *node) scanPaths(paths ...string) {
	n.t.Helper()
	q := url.Values{"folder": {folderID}, "sub": paths}
	if err := n.doTimeout(scanTimeout, "POST", "/rest/db/scan?"+q.Encode(), nil, nil); err != nil {
		n.t.Fatalf("%s: %v", n.name, err)
	}
}

// change is one change the user makes on the phone.
type change struct {
	Kind string `json:"kind"` // "new", "delete" or "rename"
	From string `json:"from,omitempty"`
	To   string `json:"to,omitempty"`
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

// ignoreLines unignores exactly the paths of c and their parent
// directories, but nothing else inside those directories. Syncthing applies
// the first matching line, and a line for a directory also matches its
// contents.
func (c change) ignoreLines() []string {
	var lines, dirs []string
	for _, p := range c.paths() {
		lines = append(lines, "!/"+escapePattern(p))
		for _, d := range ancestors(p) {
			if !slices.Contains(dirs, d) {
				dirs = append(dirs, d)
			}
		}
	}
	slices.SortStableFunc(dirs, func(a, b string) int { return strings.Count(b, "/") - strings.Count(a, "/") })
	for _, d := range dirs {
		lines = append(lines, "/"+escapePattern(d)+"/*", "!/"+escapePattern(d))
	}
	return append(lines, "*")
}

// escapePattern escapes the glob characters of a name for an ignore line.
// Every generated line starts with "/" or "!/", so the characters special
// only at the start of a line need nothing. Backslash is Syncthing's escape
// character outside Windows.
func escapePattern(name string) string {
	var b strings.Builder
	for _, r := range name {
		if strings.ContainsRune(`\*?[]{}`, r) {
			b.WriteByte('\\')
		}
		b.WriteRune(r)
	}
	return b.String()
}

// source is the library file whose content the change publishes or removes.
func (c change) source() string {
	if c.Kind == "new" {
		return c.To
	}
	return c.From
}

type stage int

const (
	stageAll stage = iota
	stageAdopt
	stageSendOnly
	stageDisk
	stageScan
	stageConfirm
	stageRestore
)

type outcome string

const (
	applied    outcome = "applied"    // the computers have the phone's change
	superseded outcome = "superseded" // a concurrent change on a computer won
	refused    outcome = "refused"    // a path no longer holds the phone's copy
	stopped    outcome = "stopped"    // the run stopped after a stage, for a kill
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

// apply runs the switch for c, from the start, and returns after stage
// until (stageAll: to the end).
func (g *group) apply(c change, until stage) outcome {
	g.t.Helper()
	data, err := json.Marshal(c)
	if err != nil {
		g.t.Fatal(err)
	}
	writeAtomic(g.t, g.journalPath(), data)
	return g.resume(c, stageAdopt, until)
}

// resume runs stages from..until of the switch for c.
func (g *group) resume(c change, from, until stage) outcome {
	g.t.Helper()
	ph := g.phone
	won := true
	for s := from; s <= stageRestore; s++ {
		switch s {
		case stageAdopt:
			// Copies of the files the computers have, and their existing
			// parent directories, unignored and scanned while receive-only:
			// an identical copy takes the global version, a directory too.
			// Syncthing's full scans, which an ignore change or a folder
			// restart triggers, include the ignored parents of an
			// unignored file; an unadopted parent would be announced with
			// a new version once send-only.
			var held []string
			for _, p := range c.paths() {
				for _, d := range ancestors(p) {
					if !slices.Contains(held, d) && ph.dbFile(d).Global.liveDir() {
						if err := os.MkdirAll(ph.path(d), 0o700); err != nil {
							g.t.Fatal(err)
						}
						held = append(held, d)
					}
				}
				if ph.dbFile(p).Global.live() {
					copyWithTime(g.t, g.libPath(c.source()), ph.path(p))
					held = append(held, p)
				}
			}
			ph.setIgnores(c.ignoreLines())
			ph.scanPaths() // full: reconciles the parents, which a scan of a path leaves out
			g.adopted = map[string][]string{}
			for _, p := range held {
				f := ph.dbFile(p)
				if f.Local.Invalid || !slices.Equal(f.Local.Version, f.Global.Version) {
					g.restore(c)
					g.cleanup(c, false)
					return refused
				}
				if slices.Contains(c.paths(), p) {
					g.adopted[p] = f.Local.Version
				}
			}
		case stageSendOnly:
			ph.patchFolder(map[string]any{"type": "sendonly"})
			// The type change restarts the folder, which starts a full
			// scan. A scan request queues behind it, so the disk changes
			// only after it; otherwise it can announce the change early.
			ph.scanPaths(c.paths()...)
			// Until the switch the folder was receive-only with the paths
			// unignored, so Syncthing could pull a computer's newer file
			// into them. Send-only pulls nothing: check the paths once more.
			if !g.unchangedSinceAdopt(c) {
				g.restore(c)
				g.cleanup(c, false)
				return refused
			}
		case stageDisk:
			g.applyOnDisk(c)
		case stageScan:
			ph.scanPaths(c.paths()...)
		case stageConfirm:
			won = g.confirm(c)
		case stageRestore:
			g.restore(c)
		}
		if s == until {
			return stopped
		}
	}
	g.cleanup(c, won)
	if won {
		return applied
	}
	return superseded
}

// unchangedSinceAdopt reports whether every held path still has the version
// the adopt scan gave it, and every other path has no file.
func (g *group) unchangedSinceAdopt(c change) bool {
	g.t.Helper()
	for _, p := range c.paths() {
		local := g.phone.dbFile(p).Local
		if v, held := g.adopted[p]; held {
			if local.Invalid || local.Deleted || !slices.Equal(local.Version, v) {
				return false
			}
		} else if local.live() || g.phone.has(p) {
			return false
		}
	}
	return true
}

// applyOnDisk makes the folder hold the result of c: the source gone, the
// destination present with the source's content.
func (g *group) applyOnDisk(c change) {
	g.t.Helper()
	ph := g.phone
	if c.To != "" && !ph.has(c.To) {
		if c.From != "" && ph.has(c.From) {
			if err := os.MkdirAll(filepath.Dir(ph.path(c.To)), 0o700); err != nil {
				g.t.Fatal(err)
			}
			if err := os.Rename(ph.path(c.From), ph.path(c.To)); err != nil {
				g.t.Fatal(err)
			}
		} else {
			copyWithTime(g.t, g.libPath(c.source()), ph.path(c.To))
		}
	}
	if c.From != "" {
		if err := os.Remove(ph.path(c.From)); err != nil && !errors.Is(err, os.ErrNotExist) {
			g.t.Fatal(err)
		}
	}
}

// confirm waits until a computer has the phone's result for every path, or a
// concurrent change on a computer has won over it. The first computer that
// has it is enough.
func (g *group) confirm(c change) bool {
	g.t.Helper()
	won := true
	waitFor(g.t, waitTimeout, "a computer to have the phone's change", func() bool {
		for _, peer := range g.peers {
			has := true
			for _, p := range c.paths() {
				f := g.phone.dbFile(p)
				if !g.intended(c, p, f.Global) {
					won = false
					return true
				}
				has = has && f.availableOn(peer)
			}
			if has {
				return true
			}
		}
		return false
	})
	return won
}

// intended reports whether a global entry is the phone's result for path p
// of c: the source deleted, the destination the phone's file. A retry can
// find the result of an earlier attempt, so it does not compare versions.
func (g *group) intended(c change, p string, e dbEntry) bool {
	if p == c.From {
		return e.exists() && e.Deleted && !e.Invalid
	}
	info, err := os.Stat(g.libPath(c.source()))
	if err != nil {
		g.t.Fatal(err)
	}
	return e.live() && e.ModifiedBy == g.phone.id.Short().String() &&
		e.Size == info.Size() && e.Modified.Equal(info.ModTime())
}

// restore sets "*" and receive-only, then scans, so the entries of the paths
// and their parents are ignored again.
func (g *group) restore(c change) {
	g.t.Helper()
	g.phone.setIgnores([]string{"*"})
	g.phone.patchFolder(map[string]any{"type": "receiveonly"})
	g.phone.scanPaths()
}

// cleanup removes the copies from the folder, applies an accepted change to
// the library and ends the journal.
func (g *group) cleanup(c change, won bool) {
	g.t.Helper()
	for _, p := range c.paths() {
		removeWithEmptyParents(g.t, g.phone.dir, p)
	}
	if won {
		switch c.Kind {
		case "delete":
			removeWithEmptyParents(g.t, g.library, c.From)
		case "rename":
			if err := os.MkdirAll(filepath.Dir(g.libPath(c.To)), 0o700); err != nil {
				g.t.Fatal(err)
			}
			if err := os.Rename(g.libPath(c.From), g.libPath(c.To)); err != nil {
				g.t.Fatal(err)
			}
			removeWithEmptyParents(g.t, g.library, filepath.ToSlash(filepath.Dir(c.From))+"/")
		}
	}
	if err := os.Remove(g.journalPath()); err != nil {
		g.t.Fatal(err)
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

// recoverOffline runs before Syncthing starts. With a journal it restores
// receive-only and "*", so Syncthing never starts send-only, removes the
// copies at the journal's paths and ends the journal. The app then runs the
// change again; that attempt finds and completes an earlier result.
func (g *group) recoverOffline() bool {
	g.t.Helper()
	data, err := os.ReadFile(g.journalPath())
	if errors.Is(err, os.ErrNotExist) {
		return false
	}
	if err != nil {
		g.t.Fatal(err)
	}
	var c change
	if err := json.Unmarshal(data, &c); err != nil {
		g.t.Fatal(err)
	}
	path := filepath.Join(g.phone.home, "config.xml")
	fd, err := os.Open(path)
	if err != nil {
		g.t.Fatal(err)
	}
	cfg, _, err := config.ReadXML(fd, g.phone.id)
	fd.Close()
	if err != nil {
		g.t.Fatal(err)
	}
	for i := range cfg.Folders {
		if cfg.Folders[i].ID == folderID {
			cfg.Folders[i].Type = config.FolderTypeReceiveOnly
		}
	}
	g.phone.writeConfig(cfg)
	writeAtomic(g.t, g.phone.path(".stignore"), []byte("*\n"))
	for _, p := range c.paths() {
		removeWithEmptyParents(g.t, g.phone.dir, p)
	}
	if err := os.Remove(g.journalPath()); err != nil {
		g.t.Fatal(err)
	}
	return true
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
	g := newGroup(t, 2, phoneInProcess, files)
	g.hold("video/a.mkv")
	before := snapshots(t, g)
	added := map[string][]byte{"inbox/clip.mkv": randomData(3, 1<<20), "video/clip.mkv": randomData(4, 1<<20)}
	for _, name := range []string{"inbox/clip.mkv", "video/clip.mkv"} { // a new and an existing directory
		writeWithTime(t, g.libPath(name), added[name], time.Now().Add(-time.Minute))
		if got := g.apply(change{Kind: "new", To: name}, stageAll); got != applied {
			t.Fatalf("%s: change %s", name, got)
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
func TestPhoneChangeRestoreKeepsIndex(t *testing.T) {
	files := map[string][]byte{"video/a.mkv": randomData(1, 300<<10)}
	g := newGroup(t, 1, phoneBridge, files)
	clip := randomData(3, 400<<10)
	writeWithTime(t, g.libPath("inbox/clip.mkv"), clip, time.Now().Add(-time.Minute))
	c := change{Kind: "new", To: "inbox/clip.mkv"}
	if got := g.apply(c, stageConfirm); got != stopped {
		t.Fatalf("change %s", got)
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
	if got := g.resume(c, stageRestore, stageAll); got != applied {
		t.Fatalf("change %s", got)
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

// A copy with the global content takes the global version, so unignoring
// and scanning it announces nothing, also once send-only. A copy with
// another modification time is not adopted, and the change is refused.
func TestPhoneChangeHeldFileAnnouncesNothing(t *testing.T) {
	files := map[string][]byte{"video/a.mkv": randomData(1, 300<<10), "video/b.mkv": randomData(2, 300<<10)}
	g := newGroup(t, 1, phoneInProcess, files)
	g.hold("video/a.mkv")
	before, seqs := snapshots(t, g), peerSequences(t, g)
	global := g.phone.dbFile("video/a.mkv").Global

	c := change{Kind: "delete", From: "video/a.mkv"}
	if got := g.apply(c, stageSendOnly); got != stopped {
		t.Fatalf("adopt: %s", got)
	}
	g.phone.scanPaths(c.paths()...) // send-only, file unchanged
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
	g.restore(c)
	g.cleanup(c, false)
	g.waitSettled()
	assertPeers(t, g, before, nil, nil)
	assertRestored(t, g)
	result(t, "held copy adopted at %v without a computer sequence change", global.Version)

	// The same content with another modification time is a local change.
	writeWithTime(t, g.libPath("video/b.mkv"), files["video/b.mkv"], time.Now().Add(-time.Hour))
	if got := g.apply(change{Kind: "delete", From: "video/b.mkv"}, stageAll); got != refused {
		t.Fatalf("copy with another mtime: %s", got)
	}
	g.waitSettled()
	assertPeers(t, g, before, nil, nil)
	if after := peerSequences(t, g); !slices.Equal(after, seqs) {
		t.Fatalf("computer sequences %v after a refused change, before %v", after, seqs)
	}
	assertRestored(t, g)

	// Without ignorePerms the 0600 copy of the computer's 0644 file is a
	// local change too: the app's folder needs the setting.
	strict := newGroup(t, 1, phoneSubprocess, map[string][]byte{"c.mkv": randomData(5, 1000)},
		func(f *config.FolderConfiguration) { f.IgnorePerms = false })
	strict.hold("c.mkv")
	if got := strict.apply(change{Kind: "delete", From: "c.mkv"}, stageAll); got != refused {
		t.Fatalf("permissions compared: %s", got)
	}
	assertRestored(t, strict)
}

// Delete and rename of held files reach every computer; the computers
// detect the rename from the blocks and move their own file.
func TestPhoneChangeDeleteAndRename(t *testing.T) {
	files := map[string][]byte{
		"video/a.mkv": randomData(1, 300<<10), "video/b.mkv": randomData(2, 300<<10),
		"notes/c.txt": randomData(3, 1000), "keep.bin": randomData(4, 1000),
	}
	g := newGroup(t, 2, phoneInProcess, files)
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
// conflict copy.
func TestPhoneChangeConcurrent(t *testing.T) {
	files := map[string][]byte{}
	for _, name := range []string{"older.bin", "newer.bin"} {
		files[name] = randomData(uint64(len(name)), 200<<10)
	}
	g := newGroup(t, 2, phoneInProcess, files)
	computer := g.peers[0]
	now := time.Now()

	// The computer edits a file between the phone's adoption and its scan.
	race := func(c change, path string, data []byte, mtime time.Time) outcome {
		t.Helper()
		if got := g.apply(c, stageDisk); got != stopped {
			t.Fatalf("%+v: %s", c, got)
		}
		writeWithTime(t, computer.path(path), data, mtime)
		computer.scan()
		var seen dbFile
		start := time.Now()
		for {
			seen = g.phone.dbFile(path)
			if seen.Global.ModifiedBy == computer.id.Short().String() && !seen.Global.Deleted {
				break
			}
			if time.Since(start) > waitTimeout {
				t.Fatalf("phone does not see the computer's edit: phone %+v, computer %+v", seen, computer.dbFile(path))
			}
			time.Sleep(50 * time.Millisecond)
		}
		return g.resume(c, stageScan, stageAll)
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
	t.Run("new file wins over an older one", func(t *testing.T) {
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

// A kill after every stage: before Syncthing starts again, the journal
// restores receive-only and "*" and the copies are removed; the app then
// runs the change again, which completes an earlier attempt's result or makes
// the change anew. Also a kill once both computers have the change, and once
// only one computer has it while the other is off.
func TestPhoneChangeKill(t *testing.T) {
	defer setCloseTimeout(time.Second)()
	files := map[string][]byte{"keep.bin": randomData(1, 1000)}
	stages := []stage{stageAdopt, stageSendOnly, stageDisk, stageScan, stageConfirm, stageRestore}
	cases := []string{"1", "2", "3", "4", "5", "6", "both", "one"}
	for i, name := range cases {
		files["del-"+name+".bin"] = randomData(uint64(100+i), 300<<10)
		files["ren-"+name+".bin"] = randomData(uint64(200+i), 300<<10)
	}
	g := newGroup(t, 2, phoneSubprocess, files)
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
					if got := g.apply(c, stageConfirm); got != stopped {
						t.Fatalf("change %s", got)
					}
					g.waitSettled()
				case "one":
					// The first computer has the change, the second is off.
					second.stop()
					if got := g.apply(c, stageConfirm); got != stopped {
						t.Fatalf("change %s", got)
					}
				default:
					if got := g.apply(c, stages[i]); got != stopped {
						t.Fatalf("change %s", got)
					}
				}
				g.phone.kill()
				if !g.recoverOffline() {
					t.Fatal("no journal after the kill")
				}
				g.phone.startSubprocess()
				if typ := g.phone.folderType(); typ != "receiveonly" {
					t.Fatalf("phone started %s", typ)
				}
				if ign := g.phone.ignores(); !slices.Equal(ign, []string{"*"}) {
					t.Fatalf("phone started with ignores %q", ign)
				}
				g.waitSettled()
				if got := g.apply(c, stageAll); got != applied {
					t.Fatalf("run again: %s", got)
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
	g := newGroup(t, 2, phoneInProcess, files)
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
			if got := g.resume(c, stageSendOnly, stageAll); got != refused {
				t.Fatalf("change after a pull: %s", got)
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

// Names with the glob characters of ignore patterns: the change unignores
// exactly its paths, and a sibling whose name matches the unescaped pattern
// stays ignored.
func TestPhoneChangeSpecialNames(t *testing.T) {
	files := map[string][]byte{
		"[1080p] x {1}.mkv": randomData(1, 200<<10), "[1080p] y {1}.mkv": randomData(2, 200<<10),
		"a*b?.bin": randomData(3, 1000), "axbx.bin": randomData(4, 1000),
		"[dir]/f.bin": randomData(5, 1000), "d/f.bin": randomData(6, 1000),
	}
	g := newGroup(t, 2, phoneInProcess, files)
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
		if got := g.resume(c, stageSendOnly, stageAll); got != applied {
			t.Fatalf("%+v: %s", c, got)
		}
	}
	g.waitSettled()
	assertPeers(t, g, before, []string{"[1080p] x {1}.mkv", "a*b?.bin", "[dir]/f.bin"},
		map[string][]byte{"c[1].bin": files["a*b?.bin"], "[dir]/g{2}.bin": files["[dir]/f.bin"]})
	assertRestored(t, g)
}
