//go:build noassets

package bridge

// Changes from the phone. The phone's folder stays receive-only with the
// ignore set "*". For one change the bridge places copies of the affected
// library file in the folder, unignores exactly the change's paths and their
// parent directories and scans while still receive-only, so the copies take
// the global versions. It then switches the folder to send-only, checks the
// paths again, applies the change on disk, scans the paths, waits until one
// trusted computer has the result, and restores receive-only and "*".
//
// A journal in the engine home names the running change. The next start
// restores receive-only and "*" and removes the copies before Syncthing runs
// the folder; the app then runs the change again, which completes an earlier
// attempt's result or makes the change anew.

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/model"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/scanner"
	"github.com/syncthing/syncthing/lib/svcutil"
	"golang.org/x/sys/unix"
)

const (
	journalName    = "phone-change.json"
	journalVersion = 1
	// confirmPoll is how often the confirm stage reads the index.
	confirmPoll = 200 * time.Millisecond
	// changeScanTimeout bounds each scan of a change. The folder holds only
	// the change's copies, so a scan that takes longer waits behind a folder
	// restart that never finishes its first scan.
	changeScanTimeout = 5 * time.Minute
)

// Stages, in order; a progress report names the running one.
const (
	stageAdopt   = "adopt"
	stageSwitch  = "switch"
	stageDisk    = "disk"
	stageScan    = "scan"
	stageConfirm = "confirm"
	stageRestore = "restore"
)

var changeStages = []string{stageAdopt, stageSwitch, stageDisk, stageScan, stageConfirm, stageRestore}

// changeRequest is StartChange's changeJSON.
type changeRequest struct {
	ID     string `json:"id"`
	Kind   string `json:"kind"` // "new", "delete" or "rename"
	From   string `json:"from,omitempty"`
	To     string `json:"to,omitempty"`
	Source string `json:"source"`
}

func (c changeRequest) paths() []string {
	var ps []string
	for _, p := range []string{c.From, c.To} {
		if p != "" {
			ps = append(ps, p)
		}
	}
	return ps
}

// changeJournal is what recovery needs: every path and directory the bridge
// may have placed in the folder. It has no stage: recovery never depends on
// how far an attempt got.
type changeJournal struct {
	Version int      `json:"version"`
	ID      string   `json:"id"`
	Folder  string   `json:"folder"`
	Kind    string   `json:"kind"`
	From    string   `json:"from,omitempty"`
	To      string   `json:"to,omitempty"`
	Paths   []string `json:"paths"`
	Dirs    []string `json:"dirs"`
}

type changeResult struct {
	Size int64 `json:"size"`
	fileIdentity
}

type changeProgress struct {
	State       string `json:"state"` // running, applied, superseded, refused, cancelled, failed
	Stage       string `json:"stage"`
	Held        bool   `json:"held,omitempty"` // stopped by SetChangeHoldForTest
	Reason      string `json:"reason,omitempty"`
	Error       string `json:"error,omitempty"`
	ConfirmedBy string `json:"confirmedBy,omitempty"`
	Partial     bool   `json:"partial,omitempty"`
	// Mine lists the paths whose global entry is the phone's result, when
	// superseded or refused: a rename whose deletion of the old name won,
	// in this attempt or an earlier one, but whose new name lost must be
	// sent again under another name.
	Mine       []string      `json:"mine,omitempty"`
	BytesTotal int64         `json:"bytesTotal"`
	BytesDone  int64         `json:"bytesDone"`
	Result     *changeResult `json:"result,omitempty"`
}

type changeJob struct {
	id     string
	folder string
	req    changeRequest
	dir    string // the folder's directory
	home   string
	cancel context.CancelFunc
	done   chan struct{}
	resume chan struct{}

	// Of the source, read before the change starts.
	size       int64
	modTime    time.Time
	blocksHash []byte
	// toModTime is the destination's modification time: the source's, or
	// later than a deletion recorded for the destination, so the phone's
	// file wins over that deletion.
	toModTime time.Time
	// copyTime is the modification time of each held path's copy.
	copyTime map[string]time.Time

	// adopted is the global version of each held path at the adopt stage.
	adopted map[string]protocol.Vector

	mu       sync.Mutex
	progress changeProgress
}

var (
	errRefused     = errors.New("refused")
	errNoSpace     = errors.New("not enough space for the copies")
	errRestoreFail = errors.New("restore failed")
	errScanTimeout = errors.New("a scan did not finish in time")
	// holdStage is the stage after which a change waits, for tests.
	holdStage string
)

// SetChangeHoldForTest makes every later change wait after stage until
// ResumeChangeForTest or a cancel; "" turns it off. The progress then
// reports held.
func SetChangeHoldForTest(stage string) (err error) {
	defer recoverTo(&err)
	if stage != "" && !slices.Contains(changeStages, stage) {
		return fmt.Errorf("unknown stage %q", stage)
	}
	mu.Lock()
	defer mu.Unlock()
	holdStage = stage
	return nil
}

// ResumeChangeForTest lets a held change go on.
func ResumeChangeForTest(id string) (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	job, err := findChange(id)
	if err != nil {
		return err
	}
	job.mu.Lock()
	defer job.mu.Unlock()
	if !job.progress.Held {
		return errors.New("the change is not held")
	}
	job.progress.Held = false
	job.resume <- struct{}{}
	return nil
}

// StartChange starts one change in a folder and returns its job ID.
// changeJSON is {"id","kind","from","to","source"}: kind "new" (to), "delete"
// (from) or "rename" (from and to); source is the file whose content the
// change publishes or removes, an absolute path in the app's directory
// outside the engine home and the Syncthing folders. It fails at once on
// invalid names, another running job, a journal left by another change, a
// missing source, or a folder that is not receive-only with "*".
func StartChange(folder, changeJSON string) (id string, err error) {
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
	var req changeRequest
	if err := json.Unmarshal([]byte(changeJSON), &req); err != nil {
		return "", fmt.Errorf("change: %w", err)
	}
	if err := validChange(req); err != nil {
		return "", err
	}
	journal := filepath.Join(r.homeDir, journalName)
	if _, err := os.Lstat(journal); !errors.Is(err, fs.ErrNotExist) {
		return "", fmt.Errorf("a journal of another change exists (%v)", err)
	}
	cfg, ok := r.cfg.Folder(folder)
	if !ok {
		return "", fmt.Errorf("unknown folder %q", folder)
	}
	if cfg.Type != config.FolderTypeReceiveOnly {
		return "", fmt.Errorf("folder %q is %s, not receive-only", folder, cfg.Type)
	}
	lines, _, err := r.app.Internals.Ignores(folder)
	if err != nil {
		return "", err
	}
	if !slices.Equal(lines, []string{"*"}) {
		return "", fmt.Errorf("folder %q does not ignore everything", folder)
	}
	source, err := r.resolveChangeSource(req.Source)
	if err != nil {
		return "", err
	}
	dir, err := canonicalPath(cfg.Filesystem().URI())
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithCancel(context.Background())
	job := &changeJob{
		id: randomKey(), folder: folder, req: req, dir: dir, home: r.homeDir,
		cancel: cancel, done: make(chan struct{}), resume: make(chan struct{}, 1),
		progress: changeProgress{State: "running", Stage: stageAdopt},
	}
	job.req.Source = source
	r.change = job
	go job.run(ctx, r, holdStage)
	return job.id, nil
}

func validChange(c changeRequest) error {
	switch {
	case c.Kind == "new" && c.From == "" && c.To != "":
	case c.Kind == "delete" && c.From != "" && c.To == "":
	case c.Kind == "rename" && c.From != "" && c.To != "" && c.From != c.To:
	default:
		return fmt.Errorf("invalid change %q from %q to %q", c.Kind, c.From, c.To)
	}
	for _, p := range c.paths() {
		if !fs.ValidPath(p) || p == "." || strings.ContainsRune(p, '\\') || !ignoreSafe(p) {
			return fmt.Errorf("invalid change path %q", p)
		}
		first := strings.SplitN(p, "/", 2)[0]
		if strings.HasPrefix(first, ".st") || strings.HasPrefix(path.Base(p), ".syncthing.") {
			return fmt.Errorf("change path %q is reserved for Syncthing", p)
		}
	}
	return nil
}

// ignoreSafe reports whether an ignore line can name p exactly: Syncthing
// splits .stignore at line ends and trims the spaces around each line.
func ignoreSafe(p string) bool {
	if strings.TrimSpace(p) != p {
		return false
	}
	for _, r := range p {
		if r < 0x20 || r == 0x7f {
			return false
		}
	}
	return true
}

// resolveChangeSource checks that source is a regular file in the app's
// directory, outside the engine home and every Syncthing folder.
func (r *running) resolveChangeSource(source string) (string, error) {
	if !filepath.IsAbs(source) {
		return "", errors.New("change source must be an absolute path")
	}
	resolved, err := filepath.EvalSymlinks(filepath.Clean(source))
	if err != nil {
		return "", fmt.Errorf("change source: %w", err)
	}
	for _, cfg := range r.cfg.FolderList() {
		folder, err := canonicalPath(cfg.Filesystem().URI())
		if err != nil {
			return "", err
		}
		if overlap(resolved, folder) {
			return "", fmt.Errorf("change source is in Syncthing folder %q", cfg.ID)
		}
	}
	if overlap(resolved, r.homeDir) {
		return "", errors.New("change source is in the engine home")
	}
	if _, err := relativeDownloadTarget(filepath.Dir(r.homeDir), resolved); err != nil {
		return "", errors.New("change source must be inside the app-private directory containing the engine home")
	}
	info, err := os.Lstat(resolved)
	if err != nil {
		return "", err
	}
	if !info.Mode().IsRegular() {
		return "", errors.New("change source is not a regular file")
	}
	return resolved, nil
}

// ChangeProgress returns the latest snapshot of a change as JSON.
func ChangeProgress(id string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	job, err := findChange(id)
	if err != nil {
		return "", err
	}
	job.mu.Lock()
	defer job.mu.Unlock()
	return asJSON(job.progress)
}

// CancelChange ends a change at any stage and waits until the folder is
// receive-only with "*" again and the copies are gone. Cancelling the most
// recent change after it has ended is harmless.
func CancelChange(id string) (err error) {
	defer recoverTo(&err)
	mu.Lock()
	job, err := findChange(id)
	mu.Unlock()
	if err != nil {
		return err
	}
	// Other calls go on meanwhile; the restore's scans are bounded.
	job.stop()
	return nil
}

func findChange(id string) (*changeJob, error) {
	if instance == nil {
		return nil, errStopped
	}
	if instance.change == nil || instance.change.id != id {
		return nil, errors.New("unknown change")
	}
	return instance.change, nil
}

// busy reports whether a download or a change runs.
func (r *running) busy() bool {
	for _, done := range []chan struct{}{r.jobDone(), r.changeDone()} {
		if done == nil {
			continue
		}
		select {
		case <-done:
		default:
			return true
		}
	}
	return false
}

func (r *running) jobDone() chan struct{} {
	if r.job == nil {
		return nil
	}
	return r.job.done
}

func (r *running) changeDone() chan struct{} {
	if r.change == nil {
		return nil
	}
	return r.change.done
}

func (r *running) stopChange() {
	if r.change != nil {
		r.change.stop()
	}
}

func (j *changeJob) stop() {
	j.cancel()
	<-j.done
}

func (j *changeJob) setStage(stage string) {
	j.mu.Lock()
	defer j.mu.Unlock()
	j.progress.Stage = stage
}

// hold waits after stage when a test asked for it.
func (j *changeJob) hold(ctx context.Context, stage, holdAt string) error {
	if stage != holdAt {
		return nil
	}
	j.mu.Lock()
	j.progress.Held = true
	j.mu.Unlock()
	select {
	case <-j.resume:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (j *changeJob) run(ctx context.Context, r *running, holdAt string) {
	var state string
	var err error
	func() {
		defer recoverTo(&err)
		state, err = j.apply(ctx, r, holdAt)
	}()
	var mine []string
	if state == "" && errors.Is(err, errRefused) {
		// An earlier attempt may have deleted the old name everywhere.
		mine = j.mineNow(r)
	}
	j.mu.Lock()
	defer j.mu.Unlock()
	defer close(j.done)
	j.cancel()
	j.progress.Held = false
	switch {
	case err == nil:
		j.progress.State = state
	case state != "":
		// Decided before the restore failed: a computer has the result.
		j.progress.State = state
		j.progress.Error = err.Error()
	case errors.Is(err, errRefused):
		j.progress.State = "refused"
		j.progress.Mine = mine
		j.progress.Reason = strings.TrimPrefix(err.Error(), errRefused.Error()+": ")
	case errors.Is(err, context.Canceled):
		j.progress.State = "cancelled"
	default:
		j.progress.State = "failed"
		j.progress.Error = err.Error()
		switch {
		case errors.Is(err, errRestoreFail):
			j.progress.Reason = "syncthing-stopped"
		case errors.Is(err, errScanTimeout):
			j.progress.Reason = "scan-timeout"
		case errors.Is(err, errStopped):
			j.progress.Reason = "syncthing-stopped"
		case errors.Is(err, errNoSpace), errors.Is(err, unix.ENOSPC), errors.Is(err, unix.EDQUOT):
			j.progress.Reason = "no-space"
		default:
			var pathErr *fs.PathError
			if errors.As(err, &pathErr) {
				j.progress.Reason = "storage-error"
			}
		}
	}
}

// apply runs the stages and always ends with the folder restored and the
// journal gone, or with Syncthing stopped when the restore failed, so the
// next start restores it.
func (j *changeJob) apply(ctx context.Context, r *running, holdAt string) (state string, err error) {
	if err := j.readSource(ctx); err != nil {
		return "", err
	}
	paths := j.req.paths()
	var dirs []string
	for _, p := range paths {
		for _, d := range ancestors(p) {
			if !slices.Contains(dirs, d) {
				dirs = append(dirs, d)
			}
		}
	}
	journal := changeJournal{
		Version: journalVersion, ID: j.req.ID, Folder: j.folder, Kind: j.req.Kind,
		From: j.req.From, To: j.req.To, Paths: paths, Dirs: dirs,
	}
	data, err := json.Marshal(journal)
	if err != nil {
		return "", err
	}
	if err := writeDurable(j.home, journalName, data); err != nil {
		return "", err
	}
	root, err := os.OpenRoot(j.dir)
	if err != nil {
		return "", errors.Join(err, j.restore(ctx, r, nil, journal, ""))
	}
	defer root.Close()
	restored := false
	defer func() {
		if restored {
			return
		}
		if rerr := j.restore(ctx, r, root, journal, ""); rerr != nil {
			err = errors.Join(err, rerr)
		}
	}()

	if err := j.adopt(ctx, r, root, dirs); err != nil {
		return "", err
	}
	if err := j.hold(ctx, stageAdopt, holdAt); err != nil {
		return "", err
	}

	j.setStage(stageSwitch)
	if err := j.setType(r, config.FolderTypeSendOnly); err != nil {
		return "", err
	}
	// The type change restarts the folder, which starts a full scan. This
	// scan queues behind it, so the disk changes only after it.
	if err := j.scan(ctx, r, paths); err != nil {
		return "", err
	}
	// Until the switch Syncthing could pull a computer's file into the
	// unignored paths. Send-only pulls nothing: check them once more.
	if err := j.unchangedSinceAdopt(r, root); err != nil {
		return "", err
	}
	if err := j.hold(ctx, stageSwitch, holdAt); err != nil {
		return "", err
	}

	// From here a cancel looks once more whether a computer already has
	// the result, which an earlier attempt may have left too.
	j.setStage(stageDisk)
	if err := j.applyOnDisk(root); err != nil {
		return "", err
	}
	if err := j.hold(ctx, stageDisk, holdAt); err != nil {
		return j.lastLook(ctx, r, err)
	}

	j.setStage(stageScan)
	if err := j.scan(ctx, r, paths); err != nil {
		return j.lastLook(ctx, r, err)
	}
	if err := j.hold(ctx, stageScan, holdAt); err != nil {
		return j.lastLook(ctx, r, err)
	}

	j.setStage(stageConfirm)
	state, err = j.confirm(ctx, r)
	if err != nil {
		return "", err
	}
	// The result is decided: a cancel now only ends the change sooner.
	_ = j.hold(ctx, stageConfirm, holdAt)
	restored = true
	if err := j.restore(ctx, r, root, journal, holdAt); err != nil {
		return state, err
	}
	return state, nil
}

// lastLook turns a cancel into the result a computer already has, if any.
func (j *changeJob) lastLook(ctx context.Context, r *running, err error) (string, error) {
	if !errors.Is(err, context.Canceled) {
		return "", err
	}
	// Only a result counts: before its scan the phone's paths are not yet
	// global, which would read as superseded.
	if state, cerr := j.confirm(ctx, r); cerr == nil && state == "applied" {
		return state, nil
	}
	return "", err
}

// scan scans subs of the folder (all of it for nil), until ctx ends or
// changeScanTimeout passes. Syncthing rewrites the slice it scans.
func (j *changeJob) scan(ctx context.Context, r *running, subs []string) error {
	done := make(chan error, 1)
	go func(subs []string) { done <- r.app.Internals.ScanFolderSubdirs(j.folder, subs) }(slices.Clone(subs))
	timer := time.NewTimer(changeScanTimeout)
	defer timer.Stop()
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return errScanTimeout
	}
}

// readSource reads the source's size, modification time and blocks hash.
func (j *changeJob) readSource(ctx context.Context) error {
	f, err := os.Open(j.req.Source)
	if err != nil {
		return err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return err
	}
	j.size, j.modTime = info.Size(), info.ModTime()
	j.toModTime = j.modTime
	blocks, err := scanner.Blocks(ctx, f, protocol.BlockSize(info.Size()), info.Size(), nil)
	if err != nil {
		return err
	}
	j.blocksHash = protocol.BlocksHash(blocks)
	j.mu.Lock()
	if j.req.To != "" {
		j.progress.BytesTotal = j.size
	}
	j.mu.Unlock()
	return nil
}

// adopt copies the source to each path the computers have as a file, makes
// their existing parent directories, unignores the paths and their parents,
// and scans the folder while receive-only. A copy with the global content
// takes the global version; anything else is a receive-only change, and the
// change is refused.
func (j *changeJob) adopt(ctx context.Context, r *running, root *os.Root, dirs []string) error {
	in := r.app.Internals
	var heldDirs, heldFiles []string
	for _, d := range dirs {
		fi, ok, err := in.GlobalFileInfo(j.folder, d)
		if err != nil {
			return err
		}
		if ok && !fi.IsDeleted() && !fi.IsInvalid() && fi.IsDirectory() {
			heldDirs = append(heldDirs, d)
		}
	}
	self, err := protocol.DeviceIDFromString(r.myID)
	if err != nil {
		return err
	}
	j.adopted = map[string]protocol.Vector{}
	j.copyTime = map[string]time.Time{}
	for _, p := range j.req.paths() {
		fi, ok, err := in.GlobalFileInfo(j.folder, p)
		if err != nil {
			return err
		}
		switch {
		case ok && globalFileState(fi, ok) == "file":
			heldFiles = append(heldFiles, p)
			j.adopted[p] = fi.Version
			j.copyTime[p] = j.modTime
			if p == j.req.To && j.phonesResult(fi, self) {
				// An earlier attempt's result: its copy takes that time.
				j.toModTime = fi.ModTime()
				j.copyTime[p] = fi.ModTime()
			}
		case ok && p == j.req.To && fi.IsDeleted() && !fi.IsInvalid() && !j.toModTime.After(fi.ModTime()):
			// A deletion of the destination wins over an older file, the
			// conflict rule compares modification times. A file one second
			// after the deletion takes the name, and a computer's file made
			// after the deletion stays newer than it.
			j.toModTime = fi.ModTime().Truncate(time.Second).Add(time.Second)
		}
	}
	if err := j.checkSpace(int64(len(heldFiles)) * j.size); err != nil {
		return err
	}
	for _, d := range heldDirs {
		if err := root.MkdirAll(filepath.FromSlash(d), 0o700); err != nil {
			return err
		}
	}
	for _, p := range heldFiles {
		if err := copyFile(ctx, j.req.Source, root, p, j.copyTime[p]); err != nil {
			return err
		}
	}
	if err := j.setIgnores(r, ignoreLines(j.req.paths())); err != nil {
		return err
	}
	// A full scan: it reconciles the parents, which a scan of a path leaves out.
	if err := j.scan(ctx, r, nil); err != nil {
		return err
	}
	held := append(slices.Clone(heldFiles), heldDirs...)
	for page := 1; ; page++ {
		changed, err := in.LocalChangedFolderFiles(j.folder, page, 1000)
		if err != nil {
			return err
		}
		for _, f := range changed {
			if slices.Contains(held, f.Name) {
				return fmt.Errorf("%w: not-adopted", errRefused)
			}
		}
		if len(changed) < 1000 {
			break
		}
	}
	for _, p := range heldFiles {
		fi, ok, err := in.GlobalFileInfo(j.folder, p)
		if err != nil {
			return err
		}
		if !ok || !fi.Version.Equal(j.adopted[p]) {
			return fmt.Errorf("%w: not-adopted", errRefused)
		}
	}
	return nil
}

func (j *changeJob) checkSpace(need int64) error {
	if need == 0 {
		return nil
	}
	var st unix.Statfs_t
	if err := unix.Statfs(j.dir, &st); err != nil {
		return err
	}
	if int64(st.Bavail)*int64(st.Bsize) < need {
		return errNoSpace
	}
	return nil
}

// unchangedSinceAdopt checks, once send-only, that every held path still has
// the global version and the content of the adopt stage, and that every
// other path has no file.
func (j *changeJob) unchangedSinceAdopt(r *running, root *os.Root) error {
	for _, p := range j.req.paths() {
		info, statErr := root.Lstat(filepath.FromSlash(p))
		v, held := j.adopted[p]
		if !held {
			if !errors.Is(statErr, fs.ErrNotExist) {
				return fmt.Errorf("%w: changed-before-switch", errRefused)
			}
			continue
		}
		fi, ok, err := r.app.Internals.GlobalFileInfo(j.folder, p)
		if err != nil {
			return err
		}
		if statErr != nil || !info.Mode().IsRegular() || info.Size() != j.size || !info.ModTime().Equal(j.copyTime[p]) ||
			!ok || !fi.Version.Equal(v) {
			return fmt.Errorf("%w: changed-before-switch", errRefused)
		}
	}
	return nil
}

// applyOnDisk makes the folder hold the result: the source gone, the
// destination present with the source's content.
func (j *changeJob) applyOnDisk(root *os.Root) error {
	from, to := filepath.FromSlash(j.req.From), filepath.FromSlash(j.req.To)
	if j.req.To != "" {
		if _, err := root.Lstat(to); errors.Is(err, fs.ErrNotExist) {
			if err := root.MkdirAll(filepath.Dir(to), 0o700); err != nil {
				return err
			}
			if _, err := root.Lstat(from); j.req.From != "" && err == nil {
				if err := root.Rename(from, to); err != nil {
					return err
				}
				if !j.toModTime.Equal(j.modTime) {
					if err := root.Chtimes(to, j.toModTime, j.toModTime); err != nil {
						return err
					}
				}
			} else {
				if err := j.checkSpace(j.size); err != nil {
					return err
				}
				if err := copyFile(context.Background(), j.req.Source, root, j.req.To, j.toModTime); err != nil {
					return err
				}
			}
		} else if err != nil {
			return err
		}
	}
	if j.req.From != "" {
		if err := root.Remove(from); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	return nil
}

// confirm waits until every path's global entry is the intended result and
// one trusted device of the folder has all of them, or until a computer's
// change has won over the phone's.
func (j *changeJob) confirm(ctx context.Context, r *running) (string, error) {
	in := r.app.Internals
	cfg, ok := r.cfg.Folder(j.folder)
	if !ok {
		return "", fmt.Errorf("unknown folder %q", j.folder)
	}
	self, err := protocol.DeviceIDFromString(r.myID)
	if err != nil {
		return "", err
	}
	var trusted []protocol.DeviceID
	for _, d := range cfg.Devices {
		if d.DeviceID != self && d.EncryptionPassword == "" {
			trusted = append(trusted, d.DeviceID)
		}
	}
	ticker := time.NewTicker(confirmPoll)
	defer ticker.Stop()
	// After a cancel the index is read once more: a computer may have
	// taken the result since the last reading.
	final := false
	for {
		globals := map[string]protocol.FileInfo{}
		var mine []string // paths whose global entry is the phone's result
		for _, p := range j.req.paths() {
			fi, ok, err := in.GlobalFileInfo(j.folder, p)
			if err != nil {
				return "", err
			}
			if j.intended(p, fi, ok, self) {
				mine = append(mine, p)
			}
			globals[p] = fi
		}
		superseded := len(mine) < len(j.req.paths())
		var best int64 = -1
		for _, dev := range trusted {
			has := true
			for _, p := range mine {
				avail, err := in.BlockAvailability(j.folder, globals[p], protocol.BlockInfo{})
				if err != nil {
					return "", err
				}
				// For a deleted entry this is the only source: the device announced it.
				has = has && slices.ContainsFunc(avail, func(a model.Availability) bool { return a.ID == dev && !a.FromTemporary })
			}
			if has && superseded {
				// A computer's change won for some path. What is the phone's
				// result elsewhere is on a computer first, since the restore
				// withdraws the phone's copies.
				j.mu.Lock()
				j.progress.Partial = j.req.Kind == "rename" && slices.Contains(mine, j.req.To)
				j.progress.Mine = slices.Clone(mine)
				j.mu.Unlock()
				return "superseded", nil
			}
			if has {
				to := globals[j.req.To]
				j.mu.Lock()
				j.progress.ConfirmedBy = dev.String()
				j.progress.BytesDone = j.progress.BytesTotal
				if j.req.To != "" {
					j.progress.Result = &changeResult{Size: to.Size, fileIdentity: indexedIdentity(to)}
				}
				j.mu.Unlock()
				return "applied", nil
			}
			if j.req.To != "" && in.IsConnectedTo(dev) {
				need, err := in.NeedSize(j.folder, dev)
				if err == nil && (best < 0 || need.Bytes < best) {
					best = need.Bytes
				}
			}
		}
		if best >= 0 {
			j.mu.Lock()
			j.progress.BytesDone = max(0, j.progress.BytesTotal-best)
			j.mu.Unlock()
		}
		if final {
			return "", ctx.Err()
		}
		select {
		case <-ctx.Done():
			final = true
		case <-ticker.C:
		}
	}
}

// mineNow lists the paths whose global entry is the phone's result now; none
// when the index cannot be read.
func (j *changeJob) mineNow(r *running) []string {
	self, err := protocol.DeviceIDFromString(r.myID)
	if err != nil {
		return nil
	}
	var mine []string
	for _, p := range j.req.paths() {
		fi, ok, err := r.app.Internals.GlobalFileInfo(j.folder, p)
		if err != nil {
			return nil
		}
		if j.intended(p, fi, ok, self) {
			mine = append(mine, p)
		}
	}
	return mine
}

// intended reports whether the global entry of path p is the phone's result:
// the source deleted, the destination the phone's file with the source's
// content. A retry can find an earlier attempt's result, so it does not
// compare versions.
func (j *changeJob) intended(p string, fi protocol.FileInfo, ok bool, self protocol.DeviceID) bool {
	if p == j.req.From {
		return ok && fi.IsDeleted() && !fi.IsInvalid()
	}
	return ok && j.phonesResult(fi, self)
}

// phonesResult reports whether fi is a file the phone made with the source's
// content. Its time is the source's or later, see toModTime.
func (j *changeJob) phonesResult(fi protocol.FileInfo, self protocol.DeviceID) bool {
	return globalFileState(fi, true) == "file" && fi.ModifiedBy == self.Short() &&
		fi.Size == j.size && !fi.ModTime().Before(j.modTime) && bytes.Equal(fi.BlocksHash, j.blocksHash)
}

// restore sets "*" and receive-only, scans, removes the copies and ends the
// journal. When Syncthing cannot be restored it is stopped, so the next
// start restores the folder from the journal. A test hold at the restore
// stage waits before the copies go; a cancel there still removes them.
func (j *changeJob) restore(ctx context.Context, r *running, root *os.Root, journal changeJournal, holdAt string) error {
	j.setStage(stageRestore)
	err := j.setIgnores(r, []string{"*"})
	if err == nil {
		err = j.setType(r, config.FolderTypeReceiveOnly)
	}
	if err == nil {
		// Never cut short by a cancel; a scan that does not end stops Syncthing.
		err = j.scan(context.Background(), r, nil)
	}
	if err == nil {
		_ = j.hold(ctx, stageRestore, holdAt)
	}
	if err == nil && root != nil {
		err = removeCopies(root, journal)
	}
	if err == nil {
		err = removeDurable(j.home, journalName)
	}
	if err != nil {
		go r.app.Stop(svcutil.ExitError)
		return fmt.Errorf("%w: %w", errRestoreFail, err)
	}
	return nil
}

// setIgnores writes the folder's ignores. Syncthing reloads .stignore only
// when its modification time changed, and two writes can land in one tick
// of the filesystem clock, so a write that kept the time moves it on.
func (j *changeJob) setIgnores(r *running, lines []string) error {
	name := filepath.Join(j.dir, ".stignore")
	before, err := os.Stat(name)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	if err := r.app.Internals.SetIgnores(j.folder, lines); err != nil {
		return err
	}
	if before == nil {
		return nil
	}
	after, err := os.Stat(name)
	if err != nil {
		return err
	}
	if !after.ModTime().After(before.ModTime()) {
		later := before.ModTime().Add(time.Millisecond)
		return os.Chtimes(name, later, later)
	}
	return nil
}

func (j *changeJob) setType(r *running, typ config.FolderType) error {
	w, err := r.cfg.Modify(func(c *config.Configuration) {
		for i := range c.Folders {
			if c.Folders[i].ID == j.folder {
				c.Folders[i].Type = typ
			}
		}
	})
	if err != nil {
		return err
	}
	w.Wait()
	return r.cfg.Save()
}

// ignoreLines unignores exactly paths and their parent directories, but
// nothing else inside those directories. Syncthing applies the first
// matching line, and a line for a directory also matches its contents.
func ignoreLines(paths []string) []string {
	var lines, dirs []string
	for _, p := range paths {
		lines = append(lines, "!/"+escapePattern(p))
		for _, d := range ancestors(p) {
			if !slices.Contains(dirs, d) {
				dirs = append(dirs, d)
			}
		}
	}
	slices.SortStableFunc(dirs, func(a, b string) int { return strings.Count(b, "/") - strings.Count(a, "/") })
	for _, d := range dirs {
		lines = append(lines, "/"+escapePattern(d)+"/*", "!/"+escapePattern(d))
	}
	return append(lines, "*")
}

// escapePattern escapes the glob characters of a name. Every generated line
// starts with "/" or "!/", so the characters special only at the start of a
// line need nothing. Backslash is Syncthing's escape character outside
// Windows.
func escapePattern(name string) string {
	var b strings.Builder
	for _, r := range name {
		if strings.ContainsRune(`\*?[]{}`, r) {
			b.WriteByte('\\')
		}
		b.WriteRune(r)
	}
	return b.String()
}

// ancestors returns the parent directories of a folder-relative path,
// outermost first.
func ancestors(name string) []string {
	var out []string
	for d := path.Dir(name); d != "."; d = path.Dir(d) {
		out = append([]string{d}, out...)
	}
	return out
}

// copyFile copies src to name inside root with mtime, durably.
func copyFile(ctx context.Context, src string, root *os.Root, name string, mtime time.Time) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	name = filepath.FromSlash(name)
	if err := root.MkdirAll(filepath.Dir(name), 0o700); err != nil {
		return err
	}
	out, err := root.OpenFile(name, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	_, err = io.Copy(out, contextReader{ctx, in})
	if err == nil {
		err = out.Sync()
	}
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err == nil {
		err = root.Chtimes(name, mtime, mtime)
	}
	return err
}

type contextReader struct {
	ctx context.Context
	r   io.Reader
}

func (c contextReader) Read(p []byte) (int, error) {
	if err := c.ctx.Err(); err != nil {
		return 0, err
	}
	return c.r.Read(p)
}

// removeCopies removes what the journal says the bridge may have placed in
// the folder: the files at its paths and its directories while empty,
// deepest first. Symlinks are not followed.
func removeCopies(root *os.Root, journal changeJournal) error {
	for _, p := range journal.Paths {
		name := filepath.FromSlash(p)
		info, err := root.Lstat(name)
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			return err
		}
		if info.IsDir() {
			continue // not something the bridge placed
		}
		if err := root.Remove(name); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	dirs := slices.Clone(journal.Dirs)
	slices.SortStableFunc(dirs, func(a, b string) int { return strings.Count(b, "/") - strings.Count(a, "/") })
	for _, d := range dirs {
		// Remove fails on a directory that is not empty, which then stays.
		_ = root.Remove(filepath.FromSlash(d))
	}
	return nil
}

// writeDurable writes dir/name through a synced temporary file and syncs dir.
func writeDurable(dir, name string, data []byte) error {
	tmp := filepath.Join(dir, name+".tmp")
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err == nil {
		err = os.Rename(tmp, filepath.Join(dir, name))
	}
	if err == nil {
		err = syncDir(dir)
	}
	return err
}

func removeDurable(dir, name string) error {
	if err := os.Remove(filepath.Join(dir, name)); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return syncDir(dir)
}

func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}

// recoverChange runs at start, before Syncthing runs any folder. With a
// journal it sets the folder receive-only, writes "*" as its ignores,
// removes the copies and ends the journal. A journal that cannot be read
// fails the start.
func recoverChange(cfg config.Wrapper, home string) error {
	data, err := os.ReadFile(filepath.Join(home, journalName))
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("change journal: %w", err)
	}
	var journal changeJournal
	if err := json.Unmarshal(data, &journal); err != nil {
		return fmt.Errorf("change journal: %w", err)
	}
	if journal.Version != journalVersion || journal.Folder == "" {
		return fmt.Errorf("change journal: unknown version %d or no folder", journal.Version)
	}
	for _, p := range append(slices.Clone(journal.Paths), journal.Dirs...) {
		if !fs.ValidPath(p) || p == "." || !ignoreSafe(p) {
			return fmt.Errorf("change journal: invalid path %q", p)
		}
	}
	if folder, ok := cfg.Folder(journal.Folder); ok {
		w, err := cfg.Modify(func(c *config.Configuration) {
			for i := range c.Folders {
				if c.Folders[i].ID == journal.Folder {
					c.Folders[i].Type = config.FolderTypeReceiveOnly
				}
			}
		})
		if err != nil {
			return err
		}
		w.Wait()
		if err := cfg.Save(); err != nil {
			return err
		}
		root, err := os.OpenRoot(folder.Filesystem().URI())
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
		if err == nil {
			defer root.Close()
			if err := writeIgnoreAll(root); err != nil {
				return err
			}
			if err := removeCopies(root, journal); err != nil {
				return err
			}
		}
	}
	return removeDurable(home, journalName)
}

func writeIgnoreAll(root *os.Root) error {
	f, err := root.OpenFile(".stignore.tmp", os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	_, err = f.WriteString("*\n")
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err == nil {
		err = root.Rename(".stignore.tmp", ".stignore")
	}
	if err == nil {
		err = syncDirectory(root, ".")
	}
	return err
}
