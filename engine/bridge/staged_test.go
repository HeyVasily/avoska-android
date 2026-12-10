//go:build noassets

package bridge

import (
	"context"
	"encoding/json"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"testing"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/events"
	"github.com/syncthing/syncthing/lib/protocol"
)

func stagedTestPart(t *testing.T, target, folder, name string, data []byte) {
	t.Helper()
	root, err := os.OpenRoot(target)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	stage, err := openStaging(root)
	if err != nil {
		t.Fatal(err)
	}
	defer stage.Close()
	fi := testFile(data)
	fi.Name = name
	p, err := openPartial(context.Background(), stage, folder, fi)
	if err != nil {
		t.Fatal(err)
	}
	defer p.file.Close()
	if _, err := p.file.WriteAt(data, 0); err != nil {
		t.Fatal(err)
	}
	p.mark(0)
	if err := p.checkpoint(); err != nil {
		t.Fatal(err)
	}
}

func listStaged(t *testing.T, target string) []stagedFile {
	t.Helper()
	raw, err := StagedFiles(target)
	if err != nil {
		t.Fatal(err)
	}
	var files []stagedFile
	if err := json.Unmarshal([]byte(raw), &files); err != nil {
		t.Fatal(err)
	}
	return files
}

func discardStaged(t *testing.T, target, folder string, names []string, orphans bool) discardResult {
	t.Helper()
	list, _ := json.Marshal(names)
	raw, err := DiscardStaged(target, folder, string(list), orphans)
	if err != nil {
		t.Fatal(err)
	}
	var result discardResult
	if err := json.Unmarshal([]byte(raw), &result); err != nil {
		t.Fatal(err)
	}
	return result
}

func stageNames(t *testing.T, target string) []string {
	t.Helper()
	entries, err := os.ReadDir(stagingDir(target))
	if err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, e := range entries {
		names = append(names, e.Name())
	}
	return names
}

func TestStagedFilesAndDiscardWhileStopped(t *testing.T) {
	if Running() {
		t.Fatal("a bridge instance is running")
	}
	target := filepath.Join(t.TempDir(), "media")
	if err := os.Mkdir(target, 0o700); err != nil {
		t.Fatal(err)
	}
	if files := listStaged(t, target); len(files) != 0 {
		t.Fatalf("missing staging listed %+v", files)
	}
	if got := discardStaged(t, target, "f", []string{"a"}, true); got.FreedBytes != 0 || len(got.Busy) != 0 {
		t.Fatalf("missing staging discard: %+v", got)
	}
	stagedTestPart(t, target, "f", "dir/keep.mkv", []byte("kept bytes"))
	stagedTestPart(t, target, "f", "dir/drop.mkv", []byte("dropped bytes"))
	stagedTestPart(t, target, "g", "dir/drop.mkv", []byte("other folder"))
	// A part whose bitmap never reached disk has no readable name.
	orphan := filepath.Join(stagingDir(target), "0000000000000000000000000000000000000000000000000000000000000000.part")
	if err := os.WriteFile(orphan, []byte("orphan"), 0o600); err != nil {
		t.Fatal(err)
	}

	allocated, err := StagedBytes(target)
	if err != nil {
		t.Fatal(err)
	}
	size, err := strconv.ParseInt(allocated, 10, 64)
	if err != nil || size <= 0 {
		t.Fatalf("allocated bytes while stopped = %q, %v", allocated, err)
	}

	files := listStaged(t, target)
	var listed []string
	for _, f := range files {
		if f.Busy || f.Bytes <= 0 {
			t.Fatalf("stopped staging entry %+v", f)
		}
		listed = append(listed, f.Folder+"/"+f.Name)
	}
	if want := []string{"f/dir/drop.mkv", "f/dir/keep.mkv", "g/dir/drop.mkv"}; !slices.Equal(listed, want) {
		t.Fatalf("listed %v, want %v", listed, want)
	}

	got := discardStaged(t, target, "f", []string{"dir/drop.mkv", "absent"}, false)
	if got.FreedBytes <= 0 || len(got.Busy) != 0 {
		t.Fatalf("discard result %+v", got)
	}
	part, bitmap := stagingNames("f", "dir/drop.mkv")
	for _, name := range []string{part, bitmap} {
		if _, err := os.Lstat(filepath.Join(stagingDir(target), name)); !errors.Is(err, fs.ErrNotExist) {
			t.Fatalf("%s survived the discard: %v", name, err)
		}
	}
	if _, err := os.Stat(orphan); err != nil {
		t.Fatalf("orphan removed without orphans: %v", err)
	}
	if n := len(listStaged(t, target)); n != 2 {
		t.Fatalf("%d entries after discard, want 2", n)
	}

	discardStaged(t, target, "f", nil, true)
	if _, err := os.Stat(orphan); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("orphan survived: %v", err)
	}
	if n := len(stageNames(t, target)); n != 4 {
		t.Fatalf("orphan sweep removed named files: %v", stageNames(t, target))
	}
}

func TestStagedFilesIgnoreForgedBitmapNames(t *testing.T) {
	target := filepath.Join(t.TempDir(), "media")
	if err := os.Mkdir(target, 0o700); err != nil {
		t.Fatal(err)
	}
	stagedTestPart(t, target, "f", "real", []byte("real"))
	part, bitmap := stagingNames("f", "real")
	_, otherBitmap := stagingNames("f", "other")
	dir := stagingDir(target)
	// A bitmap that names another file than its own hash is not trusted.
	if err := os.Rename(filepath.Join(dir, bitmap), filepath.Join(dir, otherBitmap)); err != nil {
		t.Fatal(err)
	}
	if files := listStaged(t, target); len(files) != 0 {
		t.Fatalf("listed a forged name: %+v", files)
	}
	discardStaged(t, target, "f", nil, true)
	for _, name := range []string{part, otherBitmap} {
		if _, err := os.Lstat(filepath.Join(dir, name)); !errors.Is(err, fs.ErrNotExist) {
			t.Fatalf("unnamed %s survived the orphan sweep: %v", name, err)
		}
	}
}

func TestStagedFilesRefuseSymlinkedStaging(t *testing.T) {
	base := t.TempDir()
	target := filepath.Join(base, "media")
	elsewhere := filepath.Join(base, "elsewhere")
	if err := os.Mkdir(elsewhere, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(elsewhere, stagingDir(target)); err != nil {
		t.Fatal(err)
	}
	if _, err := StagedFiles(target); err == nil {
		t.Fatal("listed a symlinked staging directory")
	}
	if _, err := DiscardStaged(target, "f", `[]`, true); err == nil {
		t.Fatal("discarded in a symlinked staging directory")
	}
	if _, err := StagedFiles("relative/path"); err == nil {
		t.Fatal("accepted a relative target")
	}
}

// A bitmap without the file's name names no part, so the orphan sweep
// discards both.
func TestOrphanSweepDiscardsUnnamedBitmaps(t *testing.T) {
	target := t.TempDir()
	stagedTestPart(t, target, "f", "old", []byte("old"))
	part, bitmap := stagingNames("f", "old")
	path := filepath.Join(stagingDir(target), bitmap)
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var saved verifiedBlocks
	if err := json.Unmarshal(raw, &saved); err != nil {
		t.Fatal(err)
	}
	saved.Folder, saved.Name = "", ""
	if raw, err = json.Marshal(saved); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	discardStaged(t, target, "f", nil, true)
	for _, name := range []string{part, bitmap} {
		if _, err := os.Lstat(filepath.Join(stagingDir(target), name)); !errors.Is(err, fs.ErrNotExist) {
			t.Fatalf("%s of an unnamed bitmap survived the orphan sweep: %v", name, err)
		}
	}
	if _, err := os.Lstat(stagingDir(target)); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("empty staging directory survived: %v", err)
	}
}

func TestDiscardKeepsEmptyStageWhileJobOwnsIt(t *testing.T) {
	root := t.TempDir()
	target := filepath.Join(root, "library")
	stage := stagingDir(target)
	if err := os.Mkdir(stage, 0700); err != nil {
		t.Fatal(err)
	}
	home := filepath.Join(root, "home")
	id := protocol.EmptyDeviceID
	cfg := config.Wrap(filepath.Join(home, "config.xml"), config.New(id), id, events.NoopLogger)
	job := &downloadJob{stage: stage, done: make(chan struct{}), parts: make(map[string]bool)}
	mu.Lock()
	instance = &running{cfg: cfg, homeDir: home, job: job}
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		instance = nil
		mu.Unlock()
	})

	discardStaged(t, target, "f", nil, true)
	if _, err := os.Stat(stage); err != nil {
		t.Fatalf("active job lost its empty staging directory: %v", err)
	}
	close(job.done)
	discardStaged(t, target, "f", nil, true)
	if _, err := os.Lstat(stage); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("inactive job's empty staging directory survived: %v", err)
	}
}
