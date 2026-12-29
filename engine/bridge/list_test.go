//go:build noassets

package bridge

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"maps"
	"slices"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

func file(name string, sequence int64) indexedRow {
	return indexedRow{name: name, sequence: sequence, size: 5, modTime: time.UnixMilli(1_700_000_000_123), kind: protocol.FileInfoTypeFile}
}

func directory(name string, sequence int64) indexedRow {
	return indexedRow{name: name, sequence: sequence, modTime: time.UnixMilli(7), kind: protocol.FileInfoTypeDirectory}
}

func listed(t *testing.T, rows ...indexedRow) (string, []string) {
	t.Helper()
	revision, entries, err := listRows(context.Background(), slices.Values(rows))
	if err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, e := range entries {
		if e.directory {
			names = append(names, e.name+"/")
		} else {
			names = append(names, e.name)
		}
	}
	return revision, names
}

func TestListHasEveryParent(t *testing.T) {
	link := file("link", 1)
	link.kind = protocol.FileInfoTypeSymlink
	gone, ignored := file("a/gone", 1), file("a/ignored", 1)
	gone.deleted, ignored.invalid = true, true
	_, names := listed(t,
		directory("a", 1), file("a b", 1), gone, ignored, file("a/x", 1),
		file("file", 1), file("file/under", 1), link, file("link/under", 1),
		file("~syncthing~d/s/x", 1), file("~syncthing~d/y", 1))
	want := []string{"a/", "a b", "a/x", "file", "~syncthing~d/", "~syncthing~d/s/", "~syncthing~d/s/x", "~syncthing~d/y"}
	if !slices.Equal(names, want) {
		t.Fatalf("listed %q, want %q", names, want)
	}
}

// Syncthing refuses such names; the search for their parents must end all the same.
func TestListLeavesAbsoluteNamesOut(t *testing.T) {
	if _, names := listed(t, file("/", 1), file("/a", 1), file("/b/c", 1), file("x", 1)); !slices.Equal(names, []string{"x"}) {
		t.Fatalf("listed %q", names)
	}
}

func TestListRevision(t *testing.T) {
	base, _ := listed(t, file("a", 1), file("b", 2))
	if again, _ := listed(t, file("a", 1), file("b", 2)); again != base {
		t.Fatal("the same index has two revisions")
	}
	deleted, invalid := file("b", 2), file("b", 2)
	deleted.deleted, invalid.invalid = true, true
	for name, rows := range map[string][]indexedRow{
		"stored again": {file("a", 1), file("b", 3)}, "deleted": {file("a", 1), deleted}, "invalid": {file("a", 1), invalid},
		"fewer": {file("a", 1)}, "more": {file("a", 1), file("b", 2), file("c", 3)}, "empty": nil,
	} {
		if revision, _ := listed(t, rows...); revision == base {
			t.Errorf("%s: the revision is the same", name)
		}
	}
}

func TestListRefusesDisorderAndStops(t *testing.T) {
	if _, _, err := listRows(context.Background(), slices.Values([]indexedRow{file("b", 1), file("a", 2)})); err == nil {
		t.Fatal("rows out of order made a list")
	}
	ctx, cancel := context.WithCancel(context.Background())
	rows := func(yield func(indexedRow) bool) {
		_ = yield(file("a", 1))
		cancel()
		_ = yield(file("b", 2))
	}
	if _, _, err := listRows(ctx, rows); !errors.Is(err, errStopped) {
		t.Fatalf("a stop during the read: %v", err)
	}
}

// decodeList reads every page as the app does.
func decodeList(l *IndexList) (map[string]listEntry, int, error) {
	entries, pages := map[string]listEntry{}, 0
	for {
		page, err := l.Next()
		if err != nil || len(page) == 0 {
			return entries, pages, err
		}
		pages++
		in, previous := bytes.NewReader(page), ""
		for in.Len() > 0 {
			kind, _ := in.ReadByte()
			shared, _ := binary.ReadUvarint(in)
			rest, _ := binary.ReadUvarint(in)
			name := make([]byte, rest)
			_, _ = in.Read(name)
			size, _ := binary.ReadUvarint(in)
			modified, err := binary.ReadVarint(in)
			if err != nil {
				return nil, pages, err
			}
			previous = previous[:shared] + string(name)
			entries[previous] = listEntry{name: previous, directory: kind == 1, size: int64(size), modMillis: modified}
		}
	}
}

// setInstance replaces the instance until the test ends. It takes the lock, because the watch of
// an instance an earlier test stopped may still read it.
func setInstance(t *testing.T, r *running) {
	t.Helper()
	mu.Lock()
	previous := instance
	instance = r
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		instance = previous
		mu.Unlock()
	})
}

func TestListPages(t *testing.T) {
	setInstance(t, &running{})
	want := map[string]listEntry{}
	l := &IndexList{owner: instance}
	for i := range 20_000 {
		e := listEntry{name: fmt.Sprintf("Café %02d/IMG_%06d.jpg", i/400, i), size: int64(i) << 20, modMillis: int64(i) - 100, directory: i%400 == 0}
		l.entries, want[e.name] = append(l.entries, e), e
	}
	got, pages, err := decodeList(l)
	if err != nil || !maps.Equal(got, want) || pages < 3 {
		t.Fatalf("%d entries in %d pages, %v", len(got), pages, err)
	}

	l = &IndexList{owner: instance, entries: []listEntry{{name: "a"}}}
	setInstance(t, &running{}) // a new session began
	if _, err := l.Next(); !errors.Is(err, errStopped) {
		t.Fatalf("a page after a restart: %v", err)
	}
}

// The app's IndexPagesTest reads the same bytes.
func TestListPageFormat(t *testing.T) {
	setInstance(t, &running{})
	l := &IndexList{owner: instance, entries: []listEntry{
		{name: "é", directory: true, modMillis: -1}, {name: "é/a.txt", size: 300, modMillis: 1_700_000_000_123}, {name: "é/è", size: 0},
	}}
	page, err := l.Next()
	if got := hex.EncodeToString(page); err != nil || got != "010002c3a900010002062f612e747874ac02f6a1abfef962000302c3a80000" {
		t.Fatalf("page %s, %v", got, err)
	}
}
