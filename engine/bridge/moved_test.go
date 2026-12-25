//go:build noassets

package bridge

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
	"golang.org/x/sys/unix"
)

// movedFixture is an app-private directory with a library and a folder.
func movedFixture(t *testing.T, files map[string]string) (string, func(name string) string) {
	t.Helper()
	private, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for _, d := range []string{"library/x", "folders"} {
		if err := os.MkdirAll(filepath.Join(private, d), 0o700); err != nil {
			t.Fatal(err)
		}
	}
	for name, content := range files {
		path := filepath.Join(private, name)
		if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return private, func(name string) string {
		data, err := os.ReadFile(filepath.Join(private, name))
		if err != nil {
			return ""
		}
		return string(data)
	}
}

func contentHash(t *testing.T, content string, blockSize int) string {
	t.Helper()
	hash, err := blocksHashOf(context.Background(), strings.NewReader(content), blockSize, int64(len(content)))
	if err != nil {
		t.Fatal(err)
	}
	return hex.EncodeToString(hash)
}

// One file that cannot go back stays in the folder, and the others go back;
// the next try moves the rest.
func TestRestoreMovedGoesOnAfterAFailure(t *testing.T) {
	private, read := movedFixture(t, map[string]string{
		"folders/x/a/1": "one", "folders/x/b/2": "two", "folders/x/3": "copy", "library/x/3": "three",
		// The library has a file where the directory of a/1 was.
		"library/x/a": "in the way",
	})
	moved := movedFiles{Dir: "folders/x"}
	for name, content := range map[string]string{"a/1": "one", "b/2": "two", "3": "three", "gone": "gone"} {
		moved.Moved = append(moved.Moved, movedFile{
			Path: name, Source: "library/x/" + name, Size: int64(len(content)), BlocksHash: contentHash(t, content, protocol.MinBlockSize),
		})
	}
	if err := restoreMoved(private, moved); err == nil {
		t.Fatal("no error for the file that cannot go back")
	}
	if read("folders/x/a/1") != "one" || read("library/x/b/2") != "two" || read("library/x/3") != "three" || read("folders/x/3") != "copy" {
		t.Fatal("a file was lost, or the others did not go back")
	}
	if err := os.Remove(filepath.Join(private, "library/x/a")); err != nil {
		t.Fatal(err)
	}
	if err := restoreMoved(private, moved); err != nil {
		t.Fatal(err)
	}
	if read("library/x/a/1") != "one" || read("folders/x/a/1") != "" {
		t.Fatal("the file did not go back at the next try")
	}
}

// Only what the journal recorded goes back, wherever it is; a computer's file
// stays, also one of the same size. Size and time prove it without a read.
func TestRestoreMovedChecksTheContent(t *testing.T) {
	const trash = "folders/x/" + trashName + "/f"
	recorded := time.Unix(1_700_000_000, 123_000_000)
	hash := contentHash(t, "mine", protocol.MinBlockSize)
	for name, tc := range map[string]struct {
		files map[string]string
		times map[string]time.Time
		hash  string
		want  string
		fails bool
	}{
		"not replaced":                 {files: map[string]string{"folders/x/f": "mine"}, times: map[string]time.Time{"folders/x/f": recorded}, hash: "not read", want: "mine"},
		"another time":                 {files: map[string]string{"folders/x/f": "mine"}, hash: hash, want: "mine"},
		"replaced once":                {files: map[string]string{"folders/x/f": "them", trash: "mine"}, hash: hash, want: "mine"},
		"replaced twice":               {files: map[string]string{"folders/x/f": "them", trash: "they"}, hash: hash},
		"replaced past the trash can":  {files: map[string]string{"folders/x/f": "them"}, hash: hash},
		"another file in the trash":    {files: map[string]string{"folders/x/f": "mine", trash: "them"}, hash: hash, want: "mine"},
		"another size":                 {files: map[string]string{"folders/x/f": "theirs"}, times: map[string]time.Time{"folders/x/f": recorded}, hash: hash},
		"its directory is a file":      {files: map[string]string{"folders/x": "them"}, hash: hash},
		"no record of the content":     {files: map[string]string{"folders/x/f": "them"}, fails: true},
		"no record, but size and time": {files: map[string]string{"folders/x/f": "mine"}, times: map[string]time.Time{"folders/x/f": recorded}, want: "mine"},
	} {
		t.Run(name, func(t *testing.T) {
			private, read := movedFixture(t, tc.files)
			for file, at := range tc.times {
				if err := os.Chtimes(filepath.Join(private, file), at, at); err != nil {
					t.Fatal(err)
				}
			}
			moved := movedFiles{Dir: "folders/x", Moved: []movedFile{
				{Path: "f", Source: "library/x/f", Size: 4, Time: recorded.UnixNano(), BlocksHash: tc.hash},
			}}
			if err := restoreMoved(private, moved); (err != nil) != tc.fails {
				t.Fatalf("restore: %v", err)
			}
			if got := read("library/x/f"); got != tc.want {
				t.Fatalf("the library has %q, want %q", got, tc.want)
			}
			if tc.want == "" {
				for file, content := range tc.files {
					if read(file) != content {
						t.Fatalf("%s was touched", file)
					}
				}
				return
			}
			info, err := os.Stat(filepath.Join(private, "library/x/f"))
			if err != nil || !info.ModTime().Equal(recorded) {
				t.Fatalf("the file has another time: %v", err)
			}
		})
	}
}

// The app's record of a file that shrank past a block size limit has the hash
// of larger blocks.
func TestRestoreMovedWithAKeptBlockSize(t *testing.T) {
	content := strings.Repeat("mine", protocol.MinBlockSize/2)
	for file, want := range map[string]bool{content: true, strings.Repeat("them", protocol.MinBlockSize/2): false} {
		private, read := movedFixture(t, map[string]string{"folders/x/f": file})
		moved := movedFiles{Dir: "folders/x", Moved: []movedFile{{
			Path: "f", Source: "library/x/f", Size: int64(len(content)), Time: 1,
			BlocksHash: contentHash(t, content, 2*protocol.MinBlockSize),
		}}}
		if err := restoreMoved(private, moved); err != nil {
			t.Fatal(err)
		}
		if got := read("library/x/f") != ""; got != want {
			t.Fatalf("the file went back: %v, want %v", got, want)
		}
	}
}

// The cause of a failure goes to a log, which must not name a file.
func TestCauseHasNoNames(t *testing.T) {
	j := &changeJob{home: "/data/engine", dir: "/data/folders/x", items: []*changeItem{{from: "trip/Plan.pdf"}}}
	missing := &os.PathError{Op: "open", Path: "/data/library/x/trip/Plan.pdf", Err: unix.ENOENT}
	for want, err := range map[string]error{
		"no such file or directory": fmt.Errorf("source: %w", missing),
		"restore failed, folder marker missing (search the docs/forum)": fmt.Errorf("%w: %w", errRestoreFail,
			errors.Join(errors.New("folder marker missing (search the docs/forum)"), errRestoreFail)),
		"*errors.errorString": errors.Join(errors.New("Plan.pdf changed"), errors.New("rename /elsewhere")),
	} {
		if got := j.cause(err); got != want {
			t.Errorf("%v: %q, want %q", err, got, want)
		}
	}
}

// Between two file systems the file is copied, if there is room, and stays in
// the library.
func TestMoveInCopiesBetweenFileSystems(t *testing.T) {
	private, read := movedFixture(t, map[string]string{"library/x/d/1": "one"})
	renameFile = func(*os.Root, string, string) error { return &os.LinkError{Op: "rename", Err: unix.EXDEV} }
	t.Cleanup(func() {
		renameFile = (*os.Root).Rename
		SetFreeSpaceForTest(-1)
	})
	dir := filepath.Join(private, "folders/x")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	j := &changeJob{dir: dir, private: private, moved: movedFiles{Dir: "folders/x", Moved: []movedFile{{Path: "d/1", Source: "library/x/d/1"}}}}
	it := &changeItem{from: "d/1", source: filepath.Join(private, "library/x/d/1"), size: 3, modTime: time.Now()}
	SetFreeSpaceForTest(changeReserve + 2)
	if err := j.moveIn(context.Background(), root, it); err == nil || read("folders/x/d/1") != "" {
		t.Fatalf("copied without room: %v", err)
	}
	SetFreeSpaceForTest(changeReserve + 3)
	if err := j.moveIn(context.Background(), root, it); err != nil {
		t.Fatal(err)
	}
	if err := restoreMoved(private, j.moved); err != nil {
		t.Fatal(err)
	}
	if read("library/x/d/1") != "one" || read("folders/x/d/1") != "one" {
		t.Fatal("the copy or its source is missing")
	}
}
