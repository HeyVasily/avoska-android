//go:build noassets

package bridge

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"github.com/syncthing/syncthing/lib/model"
	"github.com/syncthing/syncthing/lib/protocol"
	"golang.org/x/sys/unix"
)

type blockSource interface {
	fileIndex
	BlockAvailability(string, protocol.FileInfo, protocol.BlockInfo) ([]model.Availability, error)
	DownloadBlock(context.Context, protocol.DeviceID, string, string, int, protocol.BlockInfo, bool) ([]byte, error)
}

type fileProgress struct {
	fileIdentity
	Name          string `json:"name"`
	BytesDone     int64  `json:"bytesDone"`
	BytesTotal    int64  `json:"bytesTotal"`
	BlocksReused  int    `json:"blocksReused"`
	BlocksFetched int    `json:"blocksFetched"`
	Completed     bool   `json:"completed"`
}

type downloadProgress struct {
	State      string         `json:"state"`
	Error      string         `json:"error,omitempty"`
	Reason     string         `json:"reason"`
	BytesDone  int64          `json:"bytesDone"`
	BytesTotal int64          `json:"bytesTotal"`
	Files      []fileProgress `json:"files"`
}

type downloadJob struct {
	id     string
	folder string
	stage  string
	// Staged part names of the job's files, for StagedFiles and DiscardStaged.
	parts   map[string]bool
	cancel  context.CancelFunc
	done    chan struct{}
	session *downloadSession

	// Serializes progress, cancellation and publication of a finished file.
	mu       sync.Mutex
	progress downloadProgress
}

// StartDownload starts one job for a folder. namesJSON is a nonempty array
// of folder-relative file names. targetDir is an absolute path under the
// engine home's parent, outside the engine home and Syncthing's folders.
// The result is the job ID.
func StartDownload(folder, namesJSON, targetDir string) (id string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	r := instance
	if r == nil {
		return "", errStopped
	}
	if r.busy() {
		return "", errors.New("a download or change is already running")
	}
	var names []string
	if err := json.Unmarshal([]byte(namesJSON), &names); err != nil {
		return "", fmt.Errorf("download names: %w", err)
	}
	if len(names) == 0 {
		return "", errors.New("empty download list")
	}
	target, err := r.resolveDownloadTarget(targetDir)
	if err != nil {
		return "", err
	}

	in := r.app.Internals
	files := make([]protocol.FileInfo, 0, len(names))
	paths := make(map[string]bool)
	for _, name := range names {
		if !fs.ValidPath(name) || name == "." || strings.ContainsRune(name, 0) {
			return "", fmt.Errorf("invalid download path %q", name)
		}
		fi, err := indexedFile(in, folder, name)
		if err != nil {
			return "", err
		}
		if paths[fi.Name] {
			continue
		}
		if err := validateBlocks(fi); err != nil {
			return "", err
		}
		files = append(files, fi)
		paths[fi.Name] = true
	}

	if err := mkdirDownloadRoot(filepath.Dir(r.homeDir), target, syncDirectory); err != nil {
		return "", err
	}
	root, err := os.OpenRoot(target)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithCancel(context.Background())
	job := &downloadJob{
		id: randomKey(), folder: folder, stage: stagingDir(target), parts: make(map[string]bool, len(files)),
		cancel: cancel, done: make(chan struct{}), session: &r.downloads,
		progress: downloadProgress{State: "running", Files: make([]fileProgress, len(files))},
	}
	for i, fi := range files {
		part, _ := stagingNames(folder, fi.Name)
		job.parts[part] = true
		job.progress.Files[i] = fileProgress{Name: fi.Name, BytesTotal: fi.Size, fileIdentity: indexedIdentity(fi)}
		job.progress.BytesTotal += fi.Size
	}
	r.job = job
	go func() {
		r.updateNearby(ctx)
		go r.watchNearby(ctx)
		job.run(ctx, in, folder, root, files)
	}()
	return job.id, nil
}

func (r *running) resolveDownloadTarget(target string) (string, error) {
	if !filepath.IsAbs(target) {
		return "", errors.New("download target must be an absolute path")
	}
	resolved, err := canonicalPath(filepath.Clean(target))
	if err != nil {
		return "", err
	}
	stage := stagingDir(resolved)
	for _, cfg := range r.cfg.FolderList() {
		folder, err := canonicalPath(cfg.Filesystem().URI())
		if err != nil {
			return "", err
		}
		if overlap(resolved, folder) || overlap(stage, folder) {
			return "", fmt.Errorf("download target overlaps Syncthing folder %q", cfg.ID)
		}
	}
	if overlap(resolved, r.homeDir) || overlap(stage, r.homeDir) {
		return "", errors.New("download target overlaps the engine home")
	}
	if _, err := relativeDownloadTarget(filepath.Dir(r.homeDir), resolved); err != nil {
		return "", err
	}
	return resolved, nil
}

// Resolve existing ancestors before the target directory itself is created.
func canonicalPath(path string) (string, error) {
	resolved, err := filepath.EvalSymlinks(path)
	if !errors.Is(err, fs.ErrNotExist) || filepath.Dir(path) == path {
		return resolved, err
	}
	parent, err := canonicalPath(filepath.Dir(path))
	if err != nil {
		return "", err
	}
	return filepath.Join(parent, filepath.Base(path)), nil
}

func overlap(a, b string) bool {
	ab, errAB := filepath.Rel(a, b)
	ba, errBA := filepath.Rel(b, a)
	return (errAB == nil && filepath.IsLocal(ab)) || (errBA == nil && filepath.IsLocal(ba))
}

// CancelDownload cancels a job and waits until workers have closed the parts.
// Cancelling the most recent job after it has ended is harmless.
func CancelDownload(id string) (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	job, err := findJob(id)
	if err != nil {
		return err
	}
	job.stop()
	return nil
}

// DownloadProgress returns the latest snapshot of a job as JSON.
func DownloadProgress(id string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	job, err := findJob(id)
	if err != nil {
		return "", err
	}
	job.mu.Lock()
	defer job.mu.Unlock()
	return asJSON(job.progress)
}

func findJob(id string) (*downloadJob, error) {
	if instance == nil {
		return nil, errStopped
	}
	if instance.job == nil || instance.job.id != id {
		return nil, errors.New("unknown download job")
	}
	return instance.job, nil
}

// stopDownloads stops a running download or change.
func (r *running) stopDownloads() {
	if r.job != nil {
		r.job.stop()
	}
	r.stopChange()
}

func (j *downloadJob) stop() {
	j.mu.Lock()
	j.cancel()
	j.mu.Unlock()
	<-j.done
}

func (j *downloadJob) run(ctx context.Context, in blockSource, folder string, root *os.Root, files []protocol.FileInfo) {
	var err error
	func() {
		defer recoverTo(&err)
		err = j.downloadFiles(ctx, in, folder, root, files)
	}()
	root.Close()
	j.mu.Lock()
	defer j.mu.Unlock()
	defer close(j.done)
	j.cancel()
	j.recordDownloadResult(err)
}

func (j *downloadJob) recordDownloadResult(err error) {
	switch {
	case err == nil:
		j.progress.State = "completed"
	case errors.Is(err, context.Canceled):
		j.progress.State = "cancelled"
	default:
		j.progress.State = "failed"
		j.progress.Error = err.Error()
		var pathErr *fs.PathError
		var errno unix.Errno
		switch {
		case errors.Is(err, errIndexChanged):
			j.progress.Reason = "index-changed"
		case errors.Is(err, errPeersFailed): // Before the codes below: it can wrap a socket's errno.
			j.progress.Reason = "peers-failed"
		case errors.Is(err, unix.ENOSPC), errors.Is(err, unix.EDQUOT):
			j.progress.Reason = "no-space"
		case errors.As(err, &pathErr), errors.As(err, &errno):
			j.progress.Reason = "storage-error"
		}
	}
}

func validateBlocks(fi protocol.FileInfo) error {
	offset := int64(0)
	for _, block := range fi.Blocks {
		if block.Offset != offset || block.Size < 0 || block.Size > protocol.MaxBlockSize ||
			len(block.Hash) != sha256.Size || int64(block.Size) > fi.Size-offset ||
			(block.Size == 0 && (fi.Size != 0 || !hashMatches(nil, block.Hash))) {
			return fmt.Errorf("invalid block list for %q", fi.Name)
		}
		offset += int64(block.Size)
	}
	if offset != fi.Size {
		return fmt.Errorf("incomplete block list for %q", fi.Name)
	}
	return nil
}

func (j *downloadJob) advance(fileIndex int, bytes int64, reused bool) {
	j.mu.Lock()
	defer j.mu.Unlock()
	p := &j.progress.Files[fileIndex]
	p.BytesDone += bytes
	j.progress.BytesDone += bytes
	if reused {
		p.BlocksReused++
	} else {
		p.BlocksFetched++
	}
}

var errBlockVerification = errors.New("SHA-256 or length mismatch")

func readVerifiedBlock(ctx context.Context, in blockSource, peer protocol.DeviceID, folder, name string, i int, block protocol.BlockInfo) (data []byte, transport bool, err error) {
	defer recoverTo(&err)
	data, err = in.DownloadBlock(ctx, peer, folder, name, i, block, false)
	if err != nil {
		// In this Syncthing pin RequestGlobal has no sentinel for a missing
		// connection. Sample the outcome itself, since the peer can reconnect
		// or disconnect before a worker can observe its state.
		transport = errors.Is(err, protocol.ErrClosed) || errors.Is(err, context.Canceled) ||
			err.Error() == "requestGlobal: no connection to device: "+peer.Short().String()
		return nil, transport, err
	}
	if len(data) != block.Size || !hashMatches(data, block.Hash) {
		return nil, false, errBlockVerification
	}
	return data, false, nil
}

func hashMatches(data, want []byte) bool {
	h := sha256.Sum256(data)
	return bytes.Equal(h[:], want)
}
