//go:build noassets

package bridge

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

// movedFixture is an app-private directory with a library and a folder.
func movedFixture(t *testing.T, files map[string]string) (string, func(name string) string) {
	t.Helper()
	private, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for _, d := range []string{"library/x", "folders/x"} {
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

// One file that cannot go back stays in the folder, and the others go back;
// the next try moves the rest.
func TestRestoreMovedGoesOnAfterAFailure(t *testing.T) {
	private, read := movedFixture(t, map[string]string{
		"folders/x/a/1": "one", "folders/x/b/2": "two", "folders/x/3": "copy", "library/x/3": "three",
		// The library has a file where the directory of a/1 was.
		"library/x/a": "in the way",
	})
	moved := movedFiles{Dir: "folders/x"}
	for _, name := range []string{"a/1", "b/2", "3", "gone"} {
		moved.Moved = append(moved.Moved, movedFile{Path: name, Source: "library/x/" + name})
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
