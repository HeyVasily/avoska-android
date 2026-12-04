//go:build noassets

package engine

import (
	"encoding/json"
	"fmt"
	"os"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
)

type globalFile struct {
	Name, State, BlocksHash, Version string
	Size                             int64
	ModTime                          time.Time
}

func jsonNames(t *testing.T, names ...string) string {
	t.Helper()
	data, err := json.Marshal(names)
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

func readGlobalFiles(t *testing.T, namesJSON string) []globalFile {
	t.Helper()
	data, err := bridge.GlobalFiles(folderID, namesJSON)
	return decodeBridge[[]globalFile](t, data, err)
}

func TestBridgeGlobalFilesStates(t *testing.T) {
	const name = "dir/movie"
	p := newBridgeIndexPair(t, map[string][]byte{name: []byte("movie")})
	if err := os.Symlink(name, p.peer.path("link")); err != nil {
		t.Fatal(err)
	}
	p.peer.scan()
	waitFor(t, waitTimeout, "symlink in the global index", func() bool {
		return readGlobalFiles(t, `["link"]`)[0].State == "other"
	})
	const names = `["dir/movie","never-indexed","dir","link"]`
	files := readGlobalFiles(t, names)
	if len(files) != 4 {
		t.Fatalf("expected four entries, got %+v", files)
	}
	for i, want := range []struct{ name, state string }{
		{name, "file"}, {"never-indexed", "absent"}, {"dir", "other"}, {"link", "other"},
	} {
		if got := files[i]; got.Name != want.name || got.State != want.state {
			t.Fatalf("entry %d: %+v, want %s/%s", i, got, want.name, want.state)
		}
	}
	raw, err := bridge.FileInfo(folderID, name)
	info := decodeBridge[bridgeFileInfo](t, raw, err)
	if got := files[0]; got.Size != info.Size || got.BlocksHash != info.BlocksHash ||
		got.BlocksHash == "" || !got.ModTime.Equal(info.ModTime) || got.Version == "" {
		t.Fatalf("global and downloadable identity disagree: %+v, %+v", got, info)
	}
	if data, err := bridge.GlobalFiles(folderID, "[]"); err != nil || data != "[]" {
		t.Fatalf("empty names returned %q, %v", data, err)
	}
	if _, err := bridge.GlobalFiles(folderID, `{"name":"dir/movie"}`); err == nil {
		t.Fatal("accepted a non-array names argument")
	}

	if err := os.Remove(p.peer.path(name)); err != nil {
		t.Fatal(err)
	}
	p.peer.scan()
	waitFor(t, waitTimeout, "explicit tombstone", func() bool {
		rows := readGlobalFiles(t, names)
		return rows[0].State == "deleted" && rows[1].State == "absent"
	})
}

func TestBridgeGlobalFilesBatchedRename(t *testing.T) {
	const count = 1200
	files := make(map[string][]byte, count)
	oldNames, newNames := make([]string, count), make([]string, count)
	for i := range count {
		oldNames[i] = fmt.Sprintf("old/%04d", i)
		newNames[i] = fmt.Sprintf("new/%04d", i)
		files[oldNames[i]] = fmt.Appendf(nil, "movie %04d", i)
	}
	p := newPairWithPhonePaused(t, bridgeIndexPairOpts(files))
	oldJSON, renameJSON := jsonNames(t, oldNames...), jsonNames(t, append(oldNames, newNames...)...)
	before := readGlobalFiles(t, oldJSON)
	for i, row := range before {
		if row.Name != oldNames[i] || row.State != "absent" {
			t.Fatalf("fresh phone: %+v", row)
		}
	}
	unpause := make(chan error, 1)
	go func() {
		unpause <- p.phone.do("PATCH", "/rest/config/folders/"+folderID, map[string]any{"paused": false}, nil)
	}()
	sawPartial := false
	var original []globalFile
	polls := pollGlobalFiles(t, oldJSON, func(rows []globalFile) bool {
		received := 0
		for i, row := range rows {
			switch row.State {
			case "absent":
			case "file":
				received++
			default:
				t.Fatalf("initial index for %q: %+v", oldNames[i], row)
			}
		}
		sawPartial = sawPartial || (received > 0 && received < count)
		original = rows
		return received == count
	})
	if err := <-unpause; err != nil {
		t.Fatal(err)
	}
	if !sawPartial {
		t.Fatalf("no partial initial index observed in %d polls", polls)
	}
	result(t, "fresh index: polled %d file names across %d polls and observed missing names remain absent", count, polls)

	if err := os.Rename(p.peer.path("old"), p.peer.path("new")); err != nil {
		t.Fatal(err)
	}
	// Change one renamed file without changing its size.
	p.peer.writeFile(newNames[0], []byte("other 0000"))
	scan := make(chan error, 1)
	go func() {
		scan <- p.peer.doTimeout(scanTimeout, "POST", "/rest/db/scan?folder="+folderID, nil, nil)
	}()
	sawPartial = false
	polls = pollGlobalFiles(t, renameJSON, func(rows []globalFile) bool {
		deleted, added := 0, 0
		for i, old := range rows[:count] {
			newFile := rows[count+i]
			if old.Name != oldNames[i] || newFile.Name != newNames[i] {
				t.Fatalf("unexpected rename entries %q and %q at %d", old.Name, newFile.Name, i)
			}
			switch old.State {
			case "file":
			case "deleted":
				deleted++
			default:
				t.Fatalf("old name during rename: %+v", old)
			}
			switch newFile.State {
			case "absent":
			case "file":
				added++
				prior := original[i]
				sameHash := newFile.BlocksHash == prior.BlocksHash
				if newFile.Size != prior.Size || newFile.BlocksHash == "" || sameHash != (i != 0) {
					t.Fatalf("rename identity: before %+v, after %+v", prior, newFile)
				}
			default:
				t.Fatalf("new name during rename: %+v", newFile)
			}
		}
		changes := deleted + added
		sawPartial = sawPartial || (changes > 0 && changes < 2*count)
		return changes == 2*count
	})
	if err := <-scan; err != nil {
		t.Fatal(err)
	}
	if !sawPartial {
		t.Fatalf("no partial rename observed in %d polls", polls)
	}
	result(t, "rename: polled %d old/new pairs across %d polls including partial arrival; %d matching identities, 1 changed hash", count, polls, count-1)
	assertOnlyIgnore(t, p.phone)
}

func pollGlobalFiles(t *testing.T, namesJSON string, complete func([]globalFile) bool) int {
	t.Helper()
	deadline := time.Now().Add(waitTimeout)
	for polls := 1; time.Now().Before(deadline); polls++ {
		if complete(readGlobalFiles(t, namesJSON)) {
			return polls
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatal("timed out waiting for global file entries")
	return 0
}
