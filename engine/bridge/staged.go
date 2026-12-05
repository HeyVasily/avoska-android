//go:build noassets

package bridge

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"syscall"

	"golang.org/x/sys/unix"
)

// The staging calls below work while Syncthing is stopped. They touch only
// the staging directory derived from the canonical target path.

type stagedFile struct {
	Folder string `json:"folder"`
	Name   string `json:"name"`
	Bytes  int64  `json:"bytes"`
	Busy   bool   `json:"busy"`
}

type discardResult struct {
	FreedBytes int64    `json:"freedBytes"`
	Busy       []string `json:"busy"`
}

// openStage opens the target's staging directory without following a
// symlink in its place. While Syncthing runs, the target is checked as for a
// download; while it is stopped, only its canonical path is used. The caller
// holds mu. A missing directory returns nil and no error.
func openStage(targetDir string) (*os.Root, error) {
	var resolved string
	var err error
	if instance != nil {
		resolved, err = instance.resolveDownloadTarget(targetDir)
	} else if !filepath.IsAbs(targetDir) {
		err = errors.New("download target must be an absolute path")
	} else {
		resolved, err = canonicalPath(filepath.Clean(targetDir))
	}
	if err != nil {
		return nil, err
	}
	dir := stagingDir(resolved)
	parent, err := os.OpenRoot(filepath.Dir(dir))
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	defer parent.Close()
	base := filepath.Base(dir)
	info, err := parent.Lstat(base)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if !info.IsDir() {
		return nil, errors.New("staging directory is not a real directory")
	}
	return parent.OpenRoot(base)
}

// busyParts returns the staged part names of a running job writing into
// stage, or nil. The caller holds mu.
func busyParts(stage *os.Root) map[string]bool {
	if instance == nil || instance.job == nil {
		return nil
	}
	job := instance.job
	select {
	case <-job.done:
		return nil
	default:
	}
	if job.stage != stage.Name() {
		return nil
	}
	return job.parts
}

type stageEntry struct {
	part, bitmap string
	folder, name string // empty when no bitmap names the part
	// legacy: a valid bitmap from a bridge that did not record the name. Its
	// part stays until a download opens it and records the name.
	legacy bool
	bytes  int64
}

// scanStage groups parts, bitmaps and bitmap temp files by their staged base
// name. A bitmap is trusted only if its folder and name hash to its own name.
func scanStage(stage *os.Root) (map[string]*stageEntry, error) {
	dir, err := stage.Open(".")
	if err != nil {
		return nil, err
	}
	defer dir.Close()
	infos, err := dir.Readdir(-1)
	if err != nil {
		return nil, err
	}
	entries := make(map[string]*stageEntry)
	for _, info := range infos {
		name := info.Name()
		base, _, _ := strings.Cut(name, ".")
		if !info.Mode().IsRegular() || len(base) != 64 {
			continue
		}
		e := entries[base]
		if e == nil {
			e = &stageEntry{}
			entries[base] = e
		}
		e.bytes += int64(info.Sys().(*syscall.Stat_t).Blocks) * 512
		switch name {
		case base + ".part":
			e.part = name
		case base + bitmapSuffix:
			e.bitmap = name
		}
	}
	for base, e := range entries {
		if e.bitmap == "" {
			continue
		}
		folder, name, legacy, ok := readStagedName(stage, e.bitmap)
		switch {
		case legacy:
			e.legacy = true
		case ok:
			if part, _ := stagingNames(folder, name); part == base+".part" {
				e.folder, e.name = folder, name
			}
		}
	}
	return entries, nil
}

// readStagedName reads the file identity of a bitmap. legacy reports a
// bitmap without one that is otherwise valid: an older bridge wrote it.
func readStagedName(stage *os.Root, bitmap string) (folder, name string, legacy, ok bool) {
	f, err := stage.OpenFile(bitmap, os.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0)
	if err != nil {
		return "", "", false, false
	}
	defer f.Close()
	var saved verifiedBlocks
	// The identity fields come first; the size bound only stops a runaway read.
	if err := json.NewDecoder(io.LimitReader(f, 64<<20)).Decode(&saved); err != nil {
		return "", "", false, false
	}
	if saved.Name == "" {
		return "", "", saved.Folder == "" && len(saved.BlocksHash) > 0 && saved.Checksum == saved.checksum(), false
	}
	return saved.Folder, saved.Name, false, true
}

// StagedFiles returns a JSON array of the staged files whose bitmap names
// them: folder, name, allocated bytes of the part and its bitmap, and busy
// when the running job writes the file. Parts without a readable name are
// not listed.
func StagedFiles(targetDir string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	files := []stagedFile{}
	stage, err := openStage(targetDir)
	if err != nil {
		return "", err
	}
	if stage != nil {
		defer stage.Close()
		entries, err := scanStage(stage)
		if err != nil {
			return "", err
		}
		busy := busyParts(stage)
		for _, e := range entries {
			if e.name == "" {
				continue
			}
			part, _ := stagingNames(e.folder, e.name)
			files = append(files, stagedFile{Folder: e.folder, Name: e.name, Bytes: e.bytes, Busy: busy[part]})
		}
	}
	sort.Slice(files, func(i, j int) bool {
		if files[i].Folder != files[j].Folder {
			return files[i].Folder < files[j].Folder
		}
		return files[i].Name < files[j].Name
	})
	return asJSON(files)
}

// DiscardStaged removes the part, bitmap and bitmap temp file of each named
// file of folder in the target's staging directory. Names the running job
// writes are skipped and returned as busy. With orphans it also removes
// parts that no bitmap names. The result is JSON with freedBytes and busy.
func DiscardStaged(targetDir, folder, namesJSON string, orphans bool) (result string, err error) {
	defer recoverTo(&err)
	var names []string
	if err := json.Unmarshal([]byte(namesJSON), &names); err != nil {
		return "", fmt.Errorf("discard names: %w", err)
	}
	mu.Lock()
	defer mu.Unlock()
	out := discardResult{Busy: []string{}}
	stage, err := openStage(targetDir)
	if err != nil || stage == nil {
		if err != nil {
			return "", err
		}
		return asJSON(out)
	}
	defer stage.Close()
	entries, err := scanStage(stage)
	if err != nil {
		return "", err
	}
	busy := busyParts(stage)
	remove := func(base string) error {
		e := entries[base]
		if e == nil {
			return nil
		}
		for _, name := range []string{base + bitmapSuffix + ".tmp", base + bitmapSuffix, base + ".part"} {
			if err := stage.Remove(name); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return err
			}
		}
		out.FreedBytes += e.bytes
		delete(entries, base)
		return nil
	}
	changed := false
	for _, name := range names {
		part, _ := stagingNames(folder, name)
		base := strings.TrimSuffix(part, ".part")
		if entries[base] == nil {
			continue
		}
		if busy[part] {
			out.Busy = append(out.Busy, name)
			continue
		}
		if err := remove(base); err != nil {
			return "", err
		}
		changed = true
	}
	if orphans {
		for base, e := range entries {
			if e.name != "" || e.legacy || busy[base+".part"] {
				continue
			}
			if err := remove(base); err != nil {
				return "", err
			}
			changed = true
		}
	}
	if changed {
		if err := syncDirectory(stage, "."); err != nil {
			return "", err
		}
	}
	return asJSON(out)
}
