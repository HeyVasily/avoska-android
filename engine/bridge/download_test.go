//go:build noassets

package bridge

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"syscall"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

func testFile(blocks ...[]byte) protocol.FileInfo {
	fi := protocol.FileInfo{Name: "movie", RawBlockSize: protocol.MinBlockSize}
	for _, data := range blocks {
		h := sha256.Sum256(data)
		fi.Blocks = append(fi.Blocks, protocol.BlockInfo{Size: len(data), Offset: fi.Size, Hash: h[:]})
		fi.Size += int64(len(data))
	}
	h := sha256.New()
	for _, block := range fi.Blocks {
		h.Write(block.Hash)
	}
	fi.BlocksHash = h.Sum(nil)
	return fi
}

func TestValidateEmptyBlockDigest(t *testing.T) {
	fi := testFile(nil)
	if err := validateBlocks(fi); err != nil {
		t.Fatalf("valid empty digest rejected: %v", err)
	}
	fi.Blocks[0].Hash = make([]byte, sha256.Size)
	if err := validateBlocks(fi); err == nil {
		t.Fatal("accepted an empty block with the wrong SHA-256")
	}
}

func TestMkdirParentsSyncsEntriesBeforeContinuing(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	const path = "new/nested/output"
	var syncs []string
	failure := errors.New("test sync failure")
	err = mkdirParents(root, path, func(root *os.Root, parent string) error {
		syncs = append(syncs, parent)
		if parent == "new" {
			if _, err := root.Stat(filepath.Dir(path)); err != nil {
				t.Fatal(err)
			}
			return failure
		}
		return syncDirectory(root, parent)
	})
	if !errors.Is(err, failure) || !slices.Equal(syncs, []string{".", "new"}) {
		t.Fatalf("parent sync failure was not propagated in order: %v, %v", syncs, err)
	}
	if _, err := root.Stat(path); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("created output before syncing its ancestor: %v", err)
	}
	syncs = nil
	if err := mkdirParents(root, path, func(root *os.Root, parent string) error {
		syncs = append(syncs, parent)
		return syncDirectory(root, parent)
	}); err != nil || !slices.Equal(syncs, []string{".", "new", "new/nested"}) {
		t.Fatalf("did not sync parents in order on retry: %v, %v", syncs, err)
	}
}

func TestMkdirDownloadRootRetryAfterKillBeforeSync(t *testing.T) {
	const childAnchor = "ENGINE_TEST_MKDIR_KILL_ANCHOR"
	const targetPath = "new/nested/output"
	if anchor := os.Getenv(childAnchor); anchor != "" {
		err := mkdirDownloadRoot(anchor, filepath.Join(anchor, targetPath), func(*os.Root, string) error {
			return syscall.Kill(os.Getpid(), syscall.SIGKILL)
		})
		t.Fatalf("child was not killed before the first parent sync: %v", err)
	}
	anchor := t.TempDir()
	self, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(self, "-test.run=^TestMkdirDownloadRootRetryAfterKillBeforeSync$")
	cmd.Env = append(os.Environ(), childAnchor+"="+anchor)
	if out, err := cmd.CombinedOutput(); err == nil {
		t.Fatalf("child unexpectedly succeeded: %s", out)
	} else {
		var exit *exec.ExitError
		if !errors.As(err, &exit) || exit.Sys().(syscall.WaitStatus).Signal() != syscall.SIGKILL {
			t.Fatalf("expected SIGKILL before the first sync: %v, %s", err, out)
		}
	}
	if _, err := os.Stat(filepath.Join(anchor, "new")); err != nil {
		t.Fatalf("child did not create the first ancestor: %v", err)
	}
	if _, err := os.Stat(filepath.Join(anchor, "new", "nested")); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("child reached the second ancestor before syncing the first: %v", err)
	}
	var syncs []string
	target := filepath.Join(anchor, targetPath)
	if err := mkdirDownloadRoot(anchor, target, func(root *os.Root, parent string) error {
		syncs = append(syncs, parent)
		return syncDirectory(root, parent)
	}); err != nil || !slices.Equal(syncs, []string{".", "new", "new/nested"}) {
		t.Fatalf("target retry skipped a parent sync: %v, %v", syncs, err)
	}
	if info, err := os.Stat(target); err != nil || !info.IsDir() {
		t.Fatalf("retry did not create the target: %v", err)
	}
}

func TestAlreadyPublishedRetrySyncsRenameAndBitmapRemoval(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	stage, err := openStaging(root)
	if err != nil {
		t.Fatal(err)
	}
	defer stage.Close()
	ctx := context.Background()
	data := []byte("checkpointed block")
	fi := testFile(data)
	fi.Name = "nested/movie"
	fi.ModifiedS = 1700000000
	if err := mkdirParents(root, "nested", syncDirectory); err != nil {
		t.Fatal(err)
	}
	p, err := openPartial(ctx, stage, "media", fi)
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
	if err := stage.Chtimes(p.part, fi.ModTime(), fi.ModTime()); err != nil {
		t.Fatal(err)
	}
	if err := p.file.Sync(); err != nil {
		t.Fatal(err)
	}
	if err := p.file.Close(); err != nil {
		t.Fatal(err)
	}
	// Leave the filesystem at the interruption point just after the rename.
	if err := os.Rename(filepath.Join(stage.Name(), p.part), filepath.Join(root.Name(), fi.Name)); err != nil {
		t.Fatal(err)
	}
	failure := errors.New("test destination sync failure")
	published, err := alreadyPublished(ctx, root, stage, "media", fi, func(dir *os.Root, name string) error {
		if dir != root || name != "nested" {
			t.Fatalf("first sync must be for the destination parent, got %s/%s", dir.Name(), name)
		}
		return failure
	})
	if published || !errors.Is(err, failure) {
		t.Fatalf("interrupted rename reported complete after a failed sync: %v, %v", published, err)
	}
	if _, err := stage.Stat(p.bitmap); err != nil {
		t.Fatalf("bitmap was discarded before the destination sync: %v", err)
	}
	var paths []string
	published, err = alreadyPublished(ctx, root, stage, "media", fi, func(dir *os.Root, name string) error {
		paths = append(paths, filepath.Join(dir.Name(), name))
		_, bitmapErr := stage.Stat(p.bitmap)
		if (dir == root && bitmapErr != nil) || (dir == stage && !errors.Is(bitmapErr, fs.ErrNotExist)) {
			t.Fatalf("bitmap cleanup out of order at sync of %s: %v", dir.Name(), bitmapErr)
		}
		return syncDirectory(dir, name)
	})
	if !published || err != nil || !slices.Equal(paths, []string{filepath.Join(root.Name(), "nested"), stage.Name()}) {
		t.Fatalf("rename retry did not sync both directories in order: %v, %v, %v", published, paths, err)
	}
}

func TestPartReplacementRechecksBitmap(t *testing.T) {
	dir := t.TempDir()
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	fi := testFile([]byte("first"), []byte("second"))
	p, err := openPartial(context.Background(), root, "media", fi)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := p.file.WriteAt([]byte("firstsecond"), 0); err != nil {
		p.file.Close()
		t.Fatal(err)
	}
	p.mark(0)
	p.mark(1)
	if err := p.checkpoint(); err != nil {
		p.file.Close()
		t.Fatal(err)
	}
	if err := p.file.Close(); err != nil {
		t.Fatal(err)
	}
	replacement := filepath.Join(dir, "replacement")
	if err := os.WriteFile(replacement, []byte("wrongsecond"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(replacement, filepath.Join(dir, p.part)); err != nil {
		t.Fatal(err)
	}
	p, err = openPartial(context.Background(), root, "media", fi)
	if err != nil {
		t.Fatal(err)
	}
	defer p.file.Close()
	if p.verified(0) || !p.verified(1) {
		t.Fatalf("replacement part reused the wrong blocks: %08b", p.state.Bits)
	}
}

const lateKillEnv = "ENGINE_BRIDGE_LATE_KILL_STAGE"

type countingReader struct {
	io.ReaderAt
	bytes int
}

func (r *countingReader) ReadAt(buf []byte, off int64) (int, error) {
	n, err := r.ReaderAt.ReadAt(buf, off)
	r.bytes += n
	return n, err
}

func TestLateKillRechecksOnlyInFlightBlocks(t *testing.T) {
	const blockSize = 128 << 10
	const durable, total = 56, 64
	data := make([][]byte, total)
	for i := range data {
		data[i] = bytes.Repeat([]byte{byte(i + 1)}, blockSize)
	}
	fi := testFile(data...)
	if dir := os.Getenv(lateKillEnv); dir != "" {
		root, err := os.OpenRoot(dir)
		if err != nil {
			t.Fatal(err)
		}
		defer root.Close()
		p, err := openPartial(context.Background(), root, "media", fi)
		if err != nil {
			t.Fatal(err)
		}
		defer p.file.Close()
		for i := range durable {
			if _, err := p.file.WriteAt(data[i], fi.Blocks[i].Offset); err != nil {
				t.Fatal(err)
			}
			p.mark(i)
		}
		if err := p.checkpoint(); err != nil {
			t.Fatal(err)
		}
		pending := []int{56, 57, 58, 59, 60, 61, 62, 63}
		if err := p.beginBatch(pending); err != nil {
			t.Fatal(err)
		}
		for _, i := range pending[:2] {
			if _, err := p.file.WriteAt(data[i], fi.Blocks[i].Offset); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := p.file.WriteAt(data[58][:blockSize/2], fi.Blocks[58].Offset); err != nil {
			t.Fatal(err)
		}
		fmt.Println("ready to kill")
		time.Sleep(time.Minute)
		t.Fatal("parent did not kill the worker")
	}

	dir := t.TempDir()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	child := exec.Command(exe, "-test.run=^TestLateKillRechecksOnlyInFlightBlocks$")
	child.Env = append(os.Environ(), lateKillEnv+"="+dir)
	child.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	stdout, err := child.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	child.Stderr = child.Stdout
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	line := make(chan string, 1)
	go func() {
		s, _ := bufio.NewReader(stdout).ReadString('\n')
		line <- s
	}()
	defer func() {
		_ = child.Process.Kill()
		_ = child.Wait()
	}()
	select {
	case got := <-line:
		if got != "ready to kill\n" {
			t.Fatalf("worker stopped before writing in-flight blocks: %q", got)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("worker never wrote the in-flight blocks")
	}
	if err := child.Process.Kill(); err != nil {
		t.Fatal(err)
	}
	if err := child.Wait(); err == nil {
		t.Fatal("worker survived SIGKILL")
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	part, bitmap := stagingNames("media", fi.Name)
	f, err := root.OpenFile(part, os.O_RDWR, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	p := partialFile{root: root, folder: "media", file: f, part: part, bitmap: bitmap}
	reader := &countingReader{ReaderAt: f}
	if err := p.load(context.Background(), fi, reader); err != nil {
		t.Fatal(err)
	}
	if reader.bytes != 2*blockSize {
		t.Fatalf("resume read %d bytes from the part, want %d", reader.bytes, 2*blockSize)
	}
	for i := range total {
		if p.verified(i) != (i < durable+2) {
			t.Fatalf("block %d verified=%v", i, p.verified(i))
		}
	}
}
