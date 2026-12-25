//go:build noassets

package engine

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"io"
	"maps"
	"os"
	"strings"
	"testing"

	"github.com/HeyVasily/avoska-android/engine/bridge"
)

type listedEntry struct {
	directory bool
	size      int64
	modMillis int64
}

type folderList struct {
	revision string
	entries  map[string]listedEntry
}

func openList(t *testing.T, folder, known string) *bridge.IndexList {
	t.Helper()
	list, err := bridge.ReadIndex(folder, known)
	if err != nil {
		t.Fatalf("read the list: %v", err)
	}
	return list
}

// readPages reads the pages left as the app does, and fails unless they hold every entry.
func readPages(t *testing.T, list *bridge.IndexList) folderList {
	t.Helper()
	out := folderList{list.Revision(), map[string]listedEntry{}}
	for {
		page, err := list.Next()
		if err != nil {
			t.Fatalf("read a page: %v", err)
		}
		if len(page) == 0 {
			break
		}
		in, name := bytes.NewReader(page), ""
		for in.Len() > 0 {
			kind, _ := in.ReadByte()
			shared, _ := binary.ReadUvarint(in)
			rest, _ := binary.ReadUvarint(in)
			suffix := make([]byte, rest)
			_, _ = io.ReadFull(in, suffix)
			size, _ := binary.ReadUvarint(in)
			modified, err := binary.ReadVarint(in)
			if err != nil {
				t.Fatalf("a page is cut off: %v", err)
			}
			name = name[:shared] + string(suffix)
			out.entries[name] = listedEntry{kind == 1, int64(size), modified}
		}
	}
	if len(out.entries) != list.Count() {
		t.Fatalf("the pages have %d entries of %d", len(out.entries), list.Count())
	}
	return out
}

func listFolder(t *testing.T, folder string) folderList {
	t.Helper()
	return readPages(t, openList(t, folder, ""))
}

// The pages of a list show one state of the index, also when a computer's change arrives between them.
func TestBridgeListIsOneView(t *testing.T) {
	files := map[string][]byte{}
	for i := range 5000 {
		files[fmt.Sprintf("a directory with a long name to fill pages %02d/file %05d with a long name.txt", i/500, i)] = []byte("x")
	}
	p := newBridgeIndexPair(t, files)
	list := openList(t, folderID, "")
	if list.Unchanged() || list.Count() != 5010 {
		t.Fatalf("the list has %d entries, unchanged %v", list.Count(), list.Unchanged())
	}
	if again := openList(t, folderID, list.Revision()); !again.Unchanged() || again.Count() != 0 {
		t.Fatal("the same index was listed again")
	}

	first := "a directory with a long name to fill pages 00/file 00000 with a long name.txt"
	last := "a directory with a long name to fill pages 09/file 04999 with a long name.txt"
	if err := os.Remove(p.peer.path(last)); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p.peer.path(first), []byte("changed"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p.peer.path("zz new.txt"), []byte("new"), 0o644); err != nil {
		t.Fatal(err)
	}
	p.peer.scan()
	var now *bridge.IndexList
	waitFor(t, waitTimeout, "the computer's three changes", func() bool {
		now = openList(t, folderID, list.Revision())
		if now.Unchanged() {
			return false
		}
		entries := readPages(t, now).entries
		_, kept := entries[last]
		return !kept && entries[first].size == 7 && entries["zz new.txt"].size == 3
	})

	before := readPages(t, list).entries
	if _, ok := before["zz new.txt"]; ok || before[first].size != 1 || before[last].size != 1 {
		t.Fatal("a page shows a later state of the index")
	}
	if maps.Equal(before, listFolder(t, folderID).entries) {
		t.Fatal("the new list is the old one")
	}
}

// A list ends with its Syncthing, and a folder that is not shared has none.
func TestBridgeListEndsWithSyncthing(t *testing.T) {
	newBridgeIndexPair(t, map[string][]byte{"a.txt": []byte("a")})
	if _, err := bridge.ReadIndex("no-such-folder", ""); err == nil || !strings.Contains(err.Error(), "unknown folder") {
		t.Fatalf("the list of an unknown folder: %v", err)
	}
	list := openList(t, folderID, "")
	if err := bridge.Stop(); err != nil {
		t.Fatal(err)
	}
	if _, err := list.Next(); err == nil {
		t.Fatal("a page was read after the stop")
	}
	if _, err := bridge.ReadIndex(folderID, ""); err == nil {
		t.Fatal("a list was read after the stop")
	}
}
