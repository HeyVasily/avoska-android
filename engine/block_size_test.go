//go:build noassets

package engine

import (
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/protocol"
)

// The sizes around Syncthing's lowest block size limit, 250 MiB: 128 KiB
// blocks below it and 256 KiB from it on.
const (
	belowLimit = protocol.DesiredPerFileBlocks*protocol.MinBlockSize - 1<<20
	aboveLimit = protocol.DesiredPerFileBlocks*protocol.MinBlockSize + 1<<20
)

// writeSparse writes a sparse file with random data at both ends.
func writeSparse(t *testing.T, path string, seed uint64, size int64, mtime time.Time) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	data := randomData(seed, 64<<10)
	for _, at := range []int64{0, size - int64(len(data))} {
		if _, err := f.WriteAt(data, at); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Chtimes(path, mtime, mtime); err != nil {
		t.Fatal(err)
	}
}

// A computer keeps a file's block size when the file grows or shrinks past a
// block size limit. The phone changes such a file like any other and
// announces no version of its own for an unchanged one; a copy with other
// content of the same size and time is still refused. A path keeps its block
// size after a deletion too, for the next file with that name.
func TestPhoneChangeKeptBlockSize(t *testing.T) {
	g := newGroup(t, 1, map[string][]byte{"keep.bin": randomData(1, 1000)})
	defer g.useT(t)
	computer := g.peers[0]
	resized := map[string]int64{
		"deleted.bin": aboveLimit, "renamed.bin": aboveLimit, "moved.bin": aboveLimit,
		"dir/a.bin": aboveLimit, "differs.bin": aboveLimit, "shrunk.bin": belowLimit,
		"window.bin": aboveLimit,
	}
	names := []string{"deleted.bin", "renamed.bin", "moved.bin", "dir/a.bin", "differs.bin", "shrunk.bin", "window.bin"}
	old, now := time.Now().Add(-2*time.Hour), time.Now().Add(-time.Hour)
	for i, name := range names {
		writeSparse(t, computer.path(name), uint64(i), belowLimit+aboveLimit-resized[name], old)
	}
	writeSparse(t, computer.path("small.bin"), 20, belowLimit, now)
	computer.scan()
	g.waitSettled()
	for i, name := range names {
		writeSparse(t, computer.path(name), uint64(10+i), resized[name], now)
		seed := uint64(10 + i)
		if name == "differs.bin" {
			seed = 30
		}
		writeSparse(t, g.libPath(name), seed, resized[name], now)
	}
	writeSparse(t, g.libPath("small.bin"), 20, belowLimit, now)
	computer.scan()
	g.waitSettled()
	for _, name := range names {
		data, err := bridge.FileInfo(folderID, name)
		if err != nil {
			t.Fatal(err)
		}
		var info struct{ Size, BlockCount int64 }
		if err := json.Unmarshal([]byte(data), &info); err != nil {
			t.Fatal(err)
		}
		if natural := int64(protocol.BlockSize(info.Size)); info.Size != resized[name] || info.BlockCount == (info.Size+natural-1)/natural {
			t.Fatalf("%s did not keep its block size: %s", name, data)
		}
		// The phone's scan takes the block size from its own entry of the ignored file.
		waitFor(t, waitTimeout, "the phone's entry of "+name, func() bool { return g.phone.dbFile(name).Local.exists() })
	}

	// apply runs a change to its end.
	apply := func(t *testing.T, c change, want outcome) {
		t.Helper()
		if got := g.apply(c, stageAll); got != want {
			t.Fatalf("%+v: %s %+v", c, got, g.last)
		}
		g.waitSettled()
		assertRestored(t, g)
	}
	gone := func(t *testing.T, name string) {
		t.Helper()
		if computer.has(name) {
			t.Fatalf("the computer still has %s", name)
		}
	}
	holds := func(t *testing.T, name string, seed uint64, size int64) {
		t.Helper()
		f, err := os.Open(computer.path(name))
		if err != nil {
			t.Fatal(err)
		}
		defer f.Close()
		data := randomData(seed, 64<<10)
		got := make([]byte, len(data))
		info, err := f.Stat()
		if err != nil || info.Size() != size {
			t.Fatalf("%s: %v, %v", name, info, err)
		}
		for _, at := range []int64{0, size - int64(len(data))} {
			if _, err := f.ReadAt(got, at); err != nil || !slices.Equal(got, data) {
				t.Fatalf("%s holds other content at %d (%v)", name, at, err)
			}
		}
	}

	t.Run("delete", func(t *testing.T) {
		g.useT(t)
		seqs, global := peerSequences(t, g), g.phone.dbFile("deleted.bin").Global
		if got := g.apply(change{Kind: "delete", From: "deleted.bin"}, stageSendOnly); got != stopped {
			t.Fatalf("%s %+v", got, g.last)
		}
		g.waitSettled()
		if local := g.phone.dbFile("deleted.bin").Local; local.Invalid || !slices.Equal(local.Version, global.Version) {
			t.Fatalf("the phone's entry %+v, global %+v", local, global)
		}
		if after := peerSequences(t, g); !slices.Equal(after, seqs) {
			t.Fatalf("computer sequences %v, before %v", after, seqs)
		}
		if got := g.resume(); got != applied {
			t.Fatalf("%s %+v", got, g.last)
		}
		g.waitSettled()
		gone(t, "deleted.bin")
		assertRestored(t, g)
	})
	// The grown file is in the folder when the computer deletes it, and comes
	// back from the trash can by its content.
	t.Run("delete on both", func(t *testing.T) {
		g.useT(t)
		if got := g.apply(change{Kind: "delete", From: "window.bin"}, stageAdopt); got != stopped {
			t.Fatalf("%s %+v", got, g.last)
		}
		if err := os.Remove(computer.path("window.bin")); err != nil {
			t.Fatal(err)
		}
		computer.scan()
		waitFor(t, waitTimeout, "the phone takes the deletion", func() bool { return !exists(t, g.phone.path("window.bin")) })
		if got := g.resume(); got != refused || g.last.Reason != "changed-before-switch" {
			t.Fatalf("%s %+v", got, g.last)
		}
		if info, err := os.Stat(g.libPath("window.bin")); err != nil || info.Size() != aboveLimit {
			t.Fatalf("the phone lost its file: %v", err)
		}
		g.waitSettled()
		assertRestored(t, g)
	})
	t.Run("rename", func(t *testing.T) {
		g.useT(t)
		apply(t, change{Kind: "rename", From: "renamed.bin", To: "renamed2.bin"}, applied)
		gone(t, "renamed.bin")
		holds(t, "renamed2.bin", 11, aboveLimit)
	})
	t.Run("move", func(t *testing.T) {
		g.useT(t)
		apply(t, change{Kind: "rename", From: "moved.bin", To: "new/moved.bin"}, applied)
		gone(t, "moved.bin")
		holds(t, "new/moved.bin", 12, aboveLimit)
	})
	t.Run("folder", func(t *testing.T) {
		g.useT(t)
		apply(t, change{Kind: "rename", From: "dir", To: "dir2", Directory: true, Files: []string{"a.bin"}}, applied)
		gone(t, "dir")
		holds(t, "dir2/a.bin", 13, aboveLimit)
	})
	t.Run("differs", func(t *testing.T) {
		g.useT(t)
		apply(t, change{Kind: "delete", From: "differs.bin"}, refused)
		if !exists(t, g.libPath("differs.bin")) {
			t.Fatal("the refused delete took the phone's file")
		}
		apply(t, change{Kind: "rename", From: "differs.bin", To: "differs2.bin"}, refused)
		holds(t, "differs.bin", 14, aboveLimit)
		gone(t, "differs2.bin")
	})
	t.Run("shrunk", func(t *testing.T) {
		g.useT(t)
		apply(t, change{Kind: "delete", From: "shrunk.bin"}, applied)
		gone(t, "shrunk.bin")
	})
	// The phone's scan hashes a file with the block size of the deleted file
	// whose name it takes.
	t.Run("name of a deleted file", func(t *testing.T) {
		g.useT(t)
		apply(t, change{Kind: "rename", From: "renamed2.bin", To: "deleted.bin"}, applied)
		gone(t, "renamed2.bin")
		holds(t, "deleted.bin", 11, aboveLimit)
	})
	// The cancel comes before the change first looks for its result.
	t.Run("name of a deleted file, cancel", func(t *testing.T) {
		g.useT(t)
		if got := g.apply(change{Kind: "rename", From: "small.bin", To: "shrunk.bin"}, stageScan); got != stopped {
			t.Fatalf("%s %+v", got, g.last)
		}
		g.waitSettled()
		if got := g.cancel(); got != applied {
			t.Fatalf("%s %+v", got, g.last)
		}
		g.waitSettled()
		gone(t, "small.bin")
		holds(t, "shrunk.bin", 20, belowLimit)
		assertRestored(t, g)
	})
	// The computer has the change, but the phone cannot read its file to
	// recognise that: the next attempt does.
	t.Run("name of a deleted file, retry", func(t *testing.T) {
		g.useT(t)
		c := change{Kind: "rename", From: "new/moved.bin", To: "renamed.bin"}
		if got := g.apply(c, stageScan); got != stopped {
			t.Fatalf("%s %+v", got, g.last)
		}
		g.waitSettled()
		source, hidden := g.libPath(c.From), g.libPath("hidden.bin")
		if err := os.Rename(source, hidden); err != nil {
			t.Fatal(err)
		}
		if err := bridge.ResumeChangeForTest(g.job); err != nil {
			t.Fatal(err)
		}
		waitFor(t, waitTimeout, "the change to end", func() bool { return g.progress().State != "running" })
		if p := g.progress(); p.State != "failed" || p.Reason != "storage-error" {
			t.Fatalf("without its file: %+v", p)
		}
		assertRestored(t, g)
		if err := os.Rename(hidden, source); err != nil {
			t.Fatal(err)
		}
		apply(t, c, applied)
		gone(t, "new/moved.bin")
		holds(t, "renamed.bin", 12, aboveLimit)
	})
}
