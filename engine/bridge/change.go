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
// A delete moves the library file into the folder instead of copying it, so it
// needs no free space, and moves it back at the disk stage: the deletion that
// the scan then announces is the file's absence from the folder. The library
// has the file again before any computer is asked; the app deletes it there.
// Until the switch Syncthing can still pull a computer's change of that path.
// Its trash can, see force, then holds the phone's file, which goes back too.
//
// A journal in the engine home names the running change. The next start moves
// the files back, restores receive-only and "*" and removes the copies before
// Syncthing runs the folder; the app then runs the change again, which
// completes an earlier attempt's result or makes the change anew.

import (
	"bytes"
	"context"
	"encoding/hex"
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
	"sync/atomic"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/syncthing/syncthing/lib/config"
	stfs "github.com/syncthing/syncthing/lib/fs"
	"github.com/syncthing/syncthing/lib/model"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/scanner"
	"github.com/syncthing/syncthing/lib/svcutil"
	"golang.org/x/sys/unix"
	"golang.org/x/text/unicode/norm"
)

const (
	journalName = "phone-change.json"
	// journalVersion 2 lists moved files. Version 1, of release 0.8.0, has only
	// copies.
	journalVersion = 2
	// confirmPoll is how often the confirm stage reads the index.
	confirmPoll = 200 * time.Millisecond
	// changeScanTimeout bounds each scan of a change. The folder holds only
	// the change's copies, so a scan that takes longer waits behind a folder
	// restart that never finishes its first scan.
	changeScanTimeout = 5 * time.Minute
	// changeReserve is the space a change leaves free, beside its copies: for
	// Syncthing's scans, which stop below the MinHomeDiskFree of force, its database, the
	// journal, the ignores and the configuration.
	changeReserve = 4 << 20
	// trashName is where Syncthing's trash can keeps a file that a pull
	// deletes or replaces in the folder.
	trashName = ".stversions"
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

// changeRequest is StartChange's changeJSON. A directory change deletes or
// renames the directory From with its files and subdirectories, named
// relative to From; each file has its own source.
type changeRequest struct {
	ID        string       `json:"id"`
	Kind      string       `json:"kind"` // "new", "delete" or "rename"
	From      string       `json:"from,omitempty"`
	To        string       `json:"to,omitempty"`
	Source    string       `json:"source,omitempty"`
	Directory bool         `json:"directory,omitempty"`
	Files     []changeFile `json:"files,omitempty"`
	Dirs      []string     `json:"dirs,omitempty"`
	// Phones are the device IDs the phone had in the change's attempts.
	Phones []string `json:"phones,omitempty"`
}

type changeFile struct {
	Name   string `json:"name"`
	Source string `json:"source"`
}

// changeItem is one file of a change: its source and destination path, or
// either alone, and the content the change publishes or removes.
type changeItem struct {
	from, to, source string

	// Of the source, read before the change starts.
	size    int64
	modTime time.Time
	// hashes are the source's blocks hashes by block size, see blocksHash.
	hashes map[int][]byte
	// toModTime is the destination's modification time: the source's, or
	// later than a deletion recorded for the destination, so the phone's
	// file wins over that deletion.
	toModTime time.Time
}

func (it *changeItem) paths() []string {
	var ps []string
	for _, p := range []string{it.from, it.to} {
		if p != "" {
			ps = append(ps, p)
		}
	}
	return ps
}

// items returns the files of the request; sources are as given.
func (c changeRequest) items() []*changeItem {
	if !c.Directory {
		return []*changeItem{{from: c.From, to: c.To, source: c.Source}}
	}
	var out []*changeItem
	for _, f := range c.Files {
		it := &changeItem{from: c.From + "/" + f.Name, source: f.Source}
		if c.To != "" {
			it.to = c.To + "/" + f.Name
		}
		out = append(out, it)
	}
	return out
}

// dirs returns the directories a directory change removes and makes, the
// changed directory first.
func (c changeRequest) dirs() (old, made []string) {
	if !c.Directory {
		return nil, nil
	}
	for _, d := range append([]string{""}, c.Dirs...) {
		join := func(base string) string {
			if d == "" {
				return base
			}
			return base + "/" + d
		}
		old = append(old, join(c.From))
		if c.To != "" {
			made = append(made, join(c.To))
		}
	}
	return old, made
}

// changeJournal is what recovery needs: every path and directory the bridge
// may have placed in the folder. It has no stage: recovery never depends on
// how far an attempt got. A file is in the folder instead of the library only
// while a journal lists it as moved.
type changeJournal struct {
	Version int      `json:"version"`
	ID      string   `json:"id"`
	Folder  string   `json:"folder"`
	Kind    string   `json:"kind"`
	From    string   `json:"from,omitempty"`
	To      string   `json:"to,omitempty"`
	Paths   []string `json:"paths"`
	Dirs    []string `json:"dirs"`
	movedFiles
}

// movedFiles are the library files a delete may have moved to their paths in
// the folder.
type movedFiles struct {
	// Dir is the folder's directory, relative to the app-private directory
	// that holds the engine home.
	Dir   string      `json:"dir,omitempty"`
	Moved []movedFile `json:"moved,omitempty"`
}

type movedFile struct {
	Path string `json:"path"` // in the folder
	// Source is the library file, relative to the app-private directory.
	Source string `json:"source"`
	// Size, Time and BlocksHash are the file's size, its modification time in Unix
	// nanoseconds, which the trash can changes, and its hash as the index has it.
	Size       int64  `json:"size"`
	Time       int64  `json:"time"`
	BlocksHash string `json:"blocksHash"` // empty when not known
}

type changeResult struct {
	Size int64 `json:"size"`
	fileIdentity
}

type changeProgress struct {
	State  string `json:"state"` // running, applied, superseded, refused, cancelled, failed
	Stage  string `json:"stage"`
	Held   bool   `json:"held,omitempty"` // stopped by SetChangeHoldForTest
	Reason string `json:"reason,omitempty"`
	Error  string `json:"error,omitempty"`
	// Cause is what Error says without the names of files, for a log.
	Cause string `json:"cause,omitempty"`
	// SpaceNeeded and SpaceFree are the bytes of a no-space failure, when
	// the check before a copy found it.
	SpaceNeeded int64  `json:"spaceNeeded,omitempty"`
	SpaceFree   int64  `json:"spaceFree,omitempty"`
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
	// Results has each new path's index entry of an applied directory change.
	Results []namedResult `json:"results,omitempty"`
	// KeptDirs lists old directories the confirming computer had not
	// deleted when an applied directory change ended: it keeps a directory
	// that holds files it ignores.
	KeptDirs []string `json:"keptDirs,omitempty"`
}

type namedResult struct {
	Name string `json:"name"`
	changeResult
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

	items []*changeItem
	// phones are the phone's own device IDs: a file any of them made can be
	// an earlier attempt's result.
	phones []protocol.ShortID
	// oldDirs and madeDirs are the directories a directory change removes
	// and makes, outermost first.
	oldDirs, madeDirs []string
	// copyTime is the modification time of each held path's copy.
	copyTime map[string]time.Time
	// byPath finds the file of each path; see item.
	byPath map[string]*changeItem

	// adopted is the global version of each held path at the adopt stage.
	adopted map[string]protocol.Vector

	// moved are the files of a delete that go into the folder by a rename
	// inside private, the app-private directory.
	moved   movedFiles
	private string

	// restoreErr is why the folder was not restored, set before done closes.
	restoreErr error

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
	// freeSpaceForTest replaces the free space a change finds, unless negative.
	freeSpaceForTest atomic.Int64
	// renameFile moves a library file into the folder; tests replace it.
	renameFile = (*os.Root).Rename
)

func init() { freeSpaceForTest.Store(-1) }

// spaceError is errNoSpace with the numbers the user can act on.
type spaceError struct{ needed, free int64 }

func (e *spaceError) Error() string { return errNoSpace.Error() }
func (e *spaceError) Unwrap() error { return errNoSpace }

// SetFreeSpaceForTest makes every later change find this much free space; a
// negative number turns it off.
func SetFreeSpaceForTest(bytes int64) { freeSpaceForTest.Store(bytes) }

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

// ResumeChangeForTest lets a held change go on. An empty id names the
// latest change: one that has not reached its hold yet passes it, and one
// that has ended or has none is left alone.
func ResumeChangeForTest(id string) (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	latest := id == ""
	if latest {
		if instance == nil || instance.change == nil {
			return nil
		}
		id = instance.change.id
	}
	job, err := findChange(id)
	if err != nil {
		return err
	}
	job.mu.Lock()
	defer job.mu.Unlock()
	if !job.progress.Held {
		if latest {
			select {
			case job.resume <- struct{}{}:
			default:
			}
			return nil
		}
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
// outside the engine home and the Syncthing folders. A directory change,
// {"id","kind","from","to","directory":true,"files","dirs"}, deletes or
// renames the directory from with every file in files ({"name","source"},
// name relative to from) and every subdirectory in dirs (relative to from);
// the index must hold nothing else under from or to. "phones" lists the
// phone's device IDs in the earlier attempts, which a restored backup may have
// replaced since: a file made under one of them is still the phone's. It fails
// at once on invalid names, another running job, a journal left by another change, a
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
	items := req.items()
	for _, it := range items {
		if it.source, err = r.resolveChangeSource(it.source); err != nil {
			return "", err
		}
	}
	dir, err := canonicalPath(cfg.Filesystem().URI())
	if err != nil {
		return "", err
	}
	var phones []protocol.ShortID
	for _, id := range append(req.Phones, r.myID) {
		if device, err := protocol.DeviceIDFromString(id); err == nil {
			phones = append(phones, device.Short())
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	job := &changeJob{
		id: randomKey(), folder: folder, req: req, dir: dir, home: r.homeDir,
		cancel: cancel, done: make(chan struct{}), resume: make(chan struct{}, 1),
		progress: changeProgress{State: "running", Stage: stageAdopt},
		items:    items,
		phones:   phones,
	}
	job.oldDirs, job.madeDirs = req.dirs()
	if err := job.planMoves(); err != nil {
		cancel()
		return "", err
	}
	r.change = job
	go job.run(ctx, r, holdStage)
	return job.id, nil
}

// planMoves lists the files a delete moves into the folder: all of them, as
// long as the folder is in the app-private directory too, as the app's are.
func (j *changeJob) planMoves() error {
	private, err := canonicalPath(filepath.Dir(j.home))
	if err != nil {
		return err
	}
	j.private = private
	dir, err := filepath.Rel(private, j.dir)
	if j.req.Kind != "delete" || err != nil || !filepath.IsLocal(dir) {
		return nil
	}
	j.moved.Dir = filepath.ToSlash(dir)
	for _, it := range j.items {
		source, err := filepath.Rel(private, it.source)
		if err != nil {
			return err
		}
		j.moved.Moved = append(j.moved.Moved, movedFile{Path: it.from, Source: filepath.ToSlash(source)})
	}
	return nil
}

func validChange(c changeRequest) error {
	switch {
	case c.Kind == "new" && c.From == "" && c.To != "" && !c.Directory:
	case c.Kind == "delete" && c.From != "" && c.To == "":
	case c.Kind == "rename" && c.From != "" && c.To != "" && c.From != c.To:
	default:
		return fmt.Errorf("invalid change %q from %q to %q", c.Kind, c.From, c.To)
	}
	if !c.Directory && (len(c.Files) > 0 || len(c.Dirs) > 0) {
		return errors.New("files and dirs belong to a directory change")
	}
	if c.Directory && (c.Source != "" || len(c.Files) == 0) {
		return errors.New("a directory change names its files, each with its own source")
	}
	if c.Directory && c.To != "" && (isUnder(c.To, c.From) || isUnder(c.From, c.To)) {
		return fmt.Errorf("cannot move %q into itself or its parent onto %q", c.From, c.To)
	}
	var all []string
	for _, it := range c.items() {
		all = append(all, it.paths()...)
	}
	old, made := c.dirs()
	all = append(append(all, old...), made...)
	seen := map[string]bool{}
	for _, p := range all {
		if !fs.ValidPath(p) || p == "." || strings.ContainsRune(p, '\\') || !ignoreSafe(p) {
			return fmt.Errorf("invalid change path %q", p)
		}
		// The phone makes no name like Syncthing's own; a computer's name has only the real ones.
		reserved := stfs.IsInternal(p)
		if c.To != "" && isUnder(p, c.To) {
			reserved = strings.HasPrefix(p, ".st")
		}
		// Syncthing announces no file with a temporary name. It does announce the files of a
		// folder with one, which a change can delete and move, but never that folder: the phone
		// makes one only inside a folder it moves.
		if stfs.IsTemporary(p) && (p == c.To || !slices.Contains(old, p) && !slices.Contains(made, p)) {
			reserved = true
		}
		if reserved {
			return fmt.Errorf("change path %q is reserved for Syncthing", p)
		}
		// Syncthing composes its patterns and index names, but not the path it matches.
		if !norm.NFC.IsNormalString(p) {
			return fmt.Errorf("change path %q is not in composed Unicode form", p)
		}
		if seen[p] {
			return fmt.Errorf("change path %q appears twice", p)
		}
		seen[p] = true
	}
	return nil
}

// isUnder reports whether p is dir or inside it.
func isUnder(p, dir string) bool { return p == dir || strings.HasPrefix(p, dir+"/") }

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
// recent change after it has ended is harmless. It fails when the folder could
// not be restored: Syncthing has then stopped.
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
	return job.restoreErr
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
	// Under j.mu, as ResumeChangeForTest checks Held: a release that came
	// before the hold lets the change pass it without ever reporting held.
	j.mu.Lock()
	select {
	case <-j.resume:
		j.mu.Unlock()
		return nil
	default:
	}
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
	case errors.Is(err, errRefused) && j.restoreErr == nil:
		j.progress.State = "refused"
		j.progress.Mine = mine
		j.progress.Reason = strings.TrimPrefix(err.Error(), errRefused.Error()+": ")
	case errors.Is(err, context.Canceled) && j.restoreErr == nil:
		j.progress.State = "cancelled"
	default:
		j.progress.State = "failed"
		j.progress.Error = err.Error()
		j.progress.Cause = j.progress.Stage + ": " + j.cause(err)
		switch {
		case errors.Is(err, errRestoreFail):
			j.progress.Reason = "syncthing-stopped"
		case errors.Is(err, errScanTimeout):
			j.progress.Reason = "scan-timeout"
		case errors.Is(err, errStopped):
			j.progress.Reason = "syncthing-stopped"
		case errors.Is(err, errNoSpace), errors.Is(err, unix.ENOSPC), errors.Is(err, unix.EDQUOT):
			j.progress.Reason = "no-space"
			var space *spaceError
			if errors.As(err, &space) {
				j.progress.SpaceNeeded, j.progress.SpaceFree = space.needed, space.free
			}
		default:
			var pathErr *fs.PathError
			var linkErr *os.LinkError
			if errors.As(err, &pathErr) || errors.As(err, &linkErr) {
				j.progress.Reason = "storage-error"
			}
		}
	}
}

// cause is the innermost errors of err by their messages, or by their type
// where a message can hold a path: the names of files stay out of the logs.
func (j *changeJob) cause(err error) string {
	names := []string{j.home, j.dir, j.private}
	for _, p := range append(j.filePaths(), append(slices.Clone(j.oldDirs), j.madeDirs...)...) {
		names = append(names, path.Base(p))
	}
	var causes []string
	var walk func(error)
	walk = func(err error) {
		switch e := err.(type) {
		case interface{ Unwrap() []error }:
			for _, inner := range e.Unwrap() {
				walk(inner)
			}
			return
		case interface{ Unwrap() error }:
			if inner := e.Unwrap(); inner != nil {
				walk(inner)
				return
			}
		}
		text := err.Error()
		if strings.Contains(" "+strings.ReplaceAll(text, "(", " "), " /") || strings.ContainsAny(text, "\"\n") ||
			slices.ContainsFunc(names, func(n string) bool { return n != "" && strings.Contains(text, n) }) {
			text = fmt.Sprintf("%T", err)
		}
		if !slices.Contains(causes, text) {
			causes = append(causes, text)
		}
	}
	walk(err)
	return strings.Join(causes, ", ")
}

// apply runs the stages and always ends with the folder restored and the
// journal gone, or with Syncthing stopped when the restore failed, so the
// next start restores it.
func (j *changeJob) apply(ctx context.Context, r *running, holdAt string) (state string, err error) {
	if err := j.readSources(ctx); err != nil {
		return "", err
	}
	// Before anything moves: without this space the folder could not be restored.
	if err := j.checkSpace(0); err != nil {
		return "", err
	}
	for i := range j.moved.Moved {
		m, it := &j.moved.Moved[i], j.items[i]
		m.Size, m.Time = it.size, it.modTime.UnixNano()
		m.BlocksHash = hex.EncodeToString(it.hashes[protocol.BlockSize(it.size)])
	}
	files := j.filePaths()
	explicit := append(slices.Clone(j.oldDirs), j.madeDirs...)
	dirs := changeDirs(files, explicit)
	// What the switch and the disk stage scan.
	paths := append(slices.Clone(files), explicit...)
	journal := changeJournal{
		Version: journalVersion, ID: j.req.ID, Folder: j.folder, Kind: j.req.Kind,
		From: j.req.From, To: j.req.To, Paths: files, Dirs: dirs, movedFiles: j.moved,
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

	if err := j.adopt(ctx, r, root, files, dirs); err != nil {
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

// filePaths lists every file path of the change, sources and destinations.
func (j *changeJob) filePaths() []string {
	var ps []string
	for _, it := range j.items {
		ps = append(ps, it.paths()...)
	}
	return ps
}

// required lists the paths whose result a computer must have: every file
// path and every directory the change makes. The old directories follow
// on a computer only when it holds nothing it ignores in them, see confirm.
// A directory with a temporary name is never announced.
func (j *changeJob) required() []string {
	return append(j.filePaths(), slices.DeleteFunc(slices.Clone(j.madeDirs), stfs.IsTemporary)...)
}

// item returns the file of the change at path p, and whether p is its
// source.
func (j *changeJob) item(p string) (*changeItem, bool) {
	if j.byPath == nil {
		j.byPath = map[string]*changeItem{}
		for _, it := range j.items {
			for _, q := range it.paths() {
				j.byPath[q] = it
			}
		}
	}
	it := j.byPath[p]
	return it, it != nil && it.from == p
}

// readSources reads each source's size, modification time and the blocks hash
// for its size.
func (j *changeJob) readSources(ctx context.Context) error {
	var total int64
	for _, it := range j.items {
		if err := it.read(ctx); err != nil {
			return err
		}
		if it.to != "" {
			total += it.size
		}
	}
	j.mu.Lock()
	j.progress.BytesTotal = total
	j.mu.Unlock()
	return nil
}

func (it *changeItem) read(ctx context.Context) error {
	info, err := os.Stat(it.source)
	if err != nil {
		return err
	}
	it.size, it.modTime = info.Size(), info.ModTime()
	it.toModTime = it.modTime
	_, err = it.blocksHash(ctx, protocol.BlockSize(it.size))
	return err
}

// blocksHash returns the source's blocks hash for a block size, and reads the
// source once for each.
func (it *changeItem) blocksHash(ctx context.Context, blockSize int) ([]byte, error) {
	if hash, ok := it.hashes[blockSize]; ok {
		return hash, nil
	}
	f, err := os.Open(it.source)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	hash, err := blocksHashOf(ctx, f, blockSize, it.size)
	if err != nil {
		return nil, err
	}
	if it.hashes == nil {
		it.hashes = map[int][]byte{}
	}
	it.hashes[blockSize] = hash
	return hash, nil
}

// hasContentOf reports whether fi has the source's content. It compares with
// the block size of fi: a scan keeps the size of the path's earlier entry, a
// deletion too, when it is half or twice the one for the file's size.
func (it *changeItem) hasContentOf(ctx context.Context, fi protocol.FileInfo) (bool, error) {
	if fi.Size != it.size || !slices.Contains(protocol.BlockSizes, fi.BlockSize()) {
		return false, nil
	}
	hash, err := it.blocksHash(ctx, fi.BlockSize())
	return err == nil && bytes.Equal(fi.BlocksHash, hash), err
}

// sameContent is hasContentOf for a file whose index entry can lack the hash:
// then only the size counts, and the scan decides.
func (it *changeItem) sameContent(ctx context.Context, fi protocol.FileInfo) (bool, error) {
	if len(fi.BlocksHash) == 0 {
		return fi.Size == it.size, nil
	}
	return it.hasContentOf(ctx, fi)
}

// blocksHashOf is the hash the index has for this content in blocks of blockSize.
func blocksHashOf(ctx context.Context, content io.Reader, blockSize int, size int64) ([]byte, error) {
	blocks, err := scanner.Blocks(ctx, content, blockSize, size, nil)
	if err != nil {
		return nil, err
	}
	return protocol.BlocksHash(blocks), nil
}

// adopt copies each source to its paths the computers have as a file, or
// moves it there for a delete once every file has the global content, makes
// the existing directories, unignores the paths and directories, and scans
// the folder while receive-only. A copy with the global content takes the
// global version; anything else is a receive-only change, and the change is
// refused.
func (j *changeJob) adopt(ctx context.Context, r *running, root *os.Root, files, dirs []string) error {
	in := r.app.Internals
	if err := j.foreignEntries(r); err != nil {
		return err
	}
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
	j.adopted = map[string]protocol.Vector{}
	j.copyTime = map[string]time.Time{}
	var need int64
	for _, it := range j.items {
		for _, p := range it.paths() {
			fi, ok, err := in.GlobalFileInfo(j.folder, p)
			if err != nil {
				return err
			}
			switch {
			case ok && globalFileState(fi, ok) == "file":
				if len(j.moved.Moved) == 0 {
					need += it.size
				} else if same, err := it.sameContent(ctx, fi); err != nil {
					return err
				} else if !same {
					// The scan would refuse it too: an outdated file stays in the library.
					return fmt.Errorf("%w: not-adopted", errRefused)
				}
				heldFiles = append(heldFiles, p)
				j.adopted[p] = fi.Version
				j.copyTime[p] = it.modTime
				if p != it.to {
					continue
				}
				if made, err := it.phonesResult(ctx, fi, j.phones); err != nil {
					return err
				} else if made {
					// An earlier attempt's result: its copy takes that time.
					it.toModTime = fi.ModTime()
					j.copyTime[p] = fi.ModTime()
				}
			case ok && p == it.to && fi.IsDeleted() && !fi.IsInvalid() && !it.toModTime.After(fi.ModTime()):
				// A deletion of the destination wins over an older file, the
				// conflict rule compares modification times. A file one second
				// after the deletion takes the name, and a computer's file made
				// after the deletion stays newer than it.
				it.toModTime = fi.ModTime().Truncate(time.Second).Add(time.Second)
			}
		}
	}
	if err := j.checkSpace(need); err != nil {
		return err
	}
	for _, d := range heldDirs {
		if err := root.MkdirAll(filepath.FromSlash(d), 0o700); err != nil {
			return err
		}
	}
	for _, p := range heldFiles {
		it, _ := j.item(p)
		if len(j.moved.Moved) > 0 {
			if err := j.moveIn(ctx, root, it); err != nil {
				return err
			}
			continue
		}
		if err := copyFile(ctx, it.source, root, p, j.copyTime[p]); err != nil {
			return err
		}
	}
	if err := j.setIgnores(r, ignoreLines(files, dirs)); err != nil {
		return err
	}
	// A full scan: it reconciles the parents, which a scan of a path leaves out.
	if err := j.scan(ctx, r, nil); err != nil {
		return err
	}
	held := map[string]bool{}
	for _, p := range append(slices.Clone(heldFiles), heldDirs...) {
		held[p] = true
	}
	for page := 1; ; page++ {
		changed, err := in.LocalChangedFolderFiles(j.folder, page, 1000)
		if err != nil {
			return err
		}
		for _, f := range changed {
			if held[f.Name] {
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
	return j.foreignEntries(r)
}

// moveIn renames the library file of a delete to its path in the folder, or
// copies it when the two are on different file systems.
func (j *changeJob) moveIn(ctx context.Context, root *os.Root, it *changeItem) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	private, err := os.OpenRoot(j.private)
	if err != nil {
		return err
	}
	defer private.Close()
	source, err := filepath.Rel(j.private, it.source)
	if err != nil {
		return err
	}
	if err := root.MkdirAll(filepath.Dir(filepath.FromSlash(it.from)), 0o700); err != nil {
		return err
	}
	to := filepath.Join(filepath.FromSlash(j.moved.Dir), filepath.FromSlash(it.from))
	err = renameFile(private, source, to)
	if !errors.Is(err, unix.EXDEV) {
		return err
	}
	if err := j.checkSpace(it.size); err != nil {
		return err
	}
	return copyFile(ctx, it.source, root, it.from, it.modTime)
}

// foreignEntries refuses a directory change when the index holds a live
// entry under its directories that is not one of its own paths, such as a
// file a computer added, or one of its directories as a file.
func (j *changeJob) foreignEntries(r *running) error {
	if !j.req.Directory {
		return nil
	}
	in := r.app.Internals
	own := map[string]bool{}
	for _, p := range append(j.filePaths(), append(slices.Clone(j.oldDirs), j.madeDirs...)...) {
		own[p] = true
	}
	// The new directory is compared ignoring case: a computer with a
	// case-insensitive filesystem could not hold both names.
	to := strings.ToLower(j.req.To)
	var others []string
	all, failed := in.AllGlobalFiles(j.folder)
	for f := range all {
		name := filepath.ToSlash(f.Name)
		if own[name] || f.Deleted {
			continue
		}
		if isUnder(name, j.req.From) || (to != "" && isUnder(strings.ToLower(name), to)) {
			others = append(others, name)
		}
	}
	if err := failed(); err != nil {
		return err
	}
	for _, name := range others {
		fi, ok, err := in.GlobalFileInfo(j.folder, name)
		if err != nil {
			return err
		}
		if ok && !fi.IsDeleted() && !fi.IsInvalid() {
			return fmt.Errorf("%w: folder-changed", errRefused)
		}
	}
	for _, d := range append(slices.Clone(j.oldDirs), j.madeDirs...) {
		fi, ok, err := in.GlobalFileInfo(j.folder, d)
		if err != nil {
			return err
		}
		if ok && !fi.IsDeleted() && !fi.IsInvalid() && !fi.IsDirectory() {
			return fmt.Errorf("%w: folder-changed", errRefused)
		}
	}
	return nil
}

// checkSpace fails unless need bytes and the reserve are free.
func (j *changeJob) checkSpace(need int64) error {
	need += changeReserve
	free := freeSpaceForTest.Load()
	if free < 0 {
		var st unix.Statfs_t
		if err := unix.Statfs(j.dir, &st); err != nil {
			return err
		}
		free = int64(st.Bavail) * int64(st.Bsize)
	}
	if free < need {
		return &spaceError{needed: need, free: free}
	}
	return nil
}

// unchangedSinceAdopt checks, once send-only, that every held path still has
// the global version and the content of the adopt stage, that every other
// path has no file, and that a directory change's directories hold nothing
// else.
func (j *changeJob) unchangedSinceAdopt(r *running, root *os.Root) error {
	for _, it := range j.items {
		for _, p := range it.paths() {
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
			if statErr != nil || !info.Mode().IsRegular() || info.Size() != it.size || !info.ModTime().Equal(j.copyTime[p]) ||
				!ok || !fi.Version.Equal(v) {
				return fmt.Errorf("%w: changed-before-switch", errRefused)
			}
		}
	}
	return j.foreignEntries(r)
}

// applyOnDisk makes the folder hold the result: each source gone, each
// destination present with its source's content, the new directories made
// and the old ones removed.
//
// The files of a delete go back to the library here, before the scan announces
// that the folder has them no more.
func (j *changeJob) applyOnDisk(root *os.Root) error {
	if err := restoreMoved(j.private, j.moved); err != nil {
		return err
	}
	for _, it := range j.items {
		if err := j.applyItem(root, it); err != nil {
			return err
		}
	}
	for _, d := range j.madeDirs {
		if err := root.MkdirAll(filepath.FromSlash(d), 0o700); err != nil {
			return err
		}
	}
	old := slices.Clone(j.oldDirs)
	slices.SortStableFunc(old, func(a, b string) int { return strings.Count(b, "/") - strings.Count(a, "/") })
	for _, d := range old {
		if err := root.Remove(filepath.FromSlash(d)); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	return nil
}

func (j *changeJob) applyItem(root *os.Root, it *changeItem) error {
	from, to := filepath.FromSlash(it.from), filepath.FromSlash(it.to)
	if it.to != "" {
		if _, err := root.Lstat(to); errors.Is(err, fs.ErrNotExist) {
			if err := root.MkdirAll(filepath.Dir(to), 0o700); err != nil {
				return err
			}
			if _, err := root.Lstat(from); it.from != "" && err == nil {
				if err := root.Rename(from, to); err != nil {
					return err
				}
				if !it.toModTime.Equal(it.modTime) {
					if err := root.Chtimes(to, it.toModTime, it.toModTime); err != nil {
						return err
					}
				}
			} else {
				if err := j.checkSpace(it.size); err != nil {
					return err
				}
				if err := copyFile(context.Background(), it.source, root, it.to, it.toModTime); err != nil {
					return err
				}
			}
		} else if err != nil {
			return err
		}
	}
	if it.from != "" {
		if err := root.Remove(from); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	return nil
}

// dirGrace is how long an applied directory change waits, once a computer
// has every file, for that computer to delete the old directories too.
var dirGrace = 10 * time.Second

// confirm waits until every required path's global entry is the intended
// result and one trusted device of the folder has all of them, or until a
// computer's change has won over the phone's.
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
	required := j.required()
	hasTo := slices.ContainsFunc(j.items, func(it *changeItem) bool { return it.to != "" })
	// devHas reports whether dev announced the global entry of every path.
	devHas := func(dev protocol.DeviceID, paths []string, globals map[string]protocol.FileInfo) (bool, error) {
		for _, p := range paths {
			avail, err := in.BlockAvailability(j.folder, globals[p], protocol.BlockInfo{})
			if err != nil {
				return false, err
			}
			// For a deleted entry or a directory this is the only source: the device announced it.
			if !slices.ContainsFunc(avail, func(a model.Availability) bool { return a.ID == dev && !a.FromTemporary }) {
				return false, nil
			}
		}
		return true, nil
	}
	ticker := time.NewTicker(confirmPoll)
	defer ticker.Stop()
	hasSince := map[protocol.DeviceID]time.Time{}
	// After a cancel the index is read once more: a computer may have
	// taken the result since the last reading. That last look reads the
	// source to its end if it must.
	final := ctx.Err() != nil
	look := ctx
poll:
	for {
		if final {
			look = context.WithoutCancel(ctx)
		}
		globals := map[string]protocol.FileInfo{}
		var mine []string // paths whose global entry is the phone's result
		for _, p := range required {
			fi, ok, err := in.GlobalFileInfo(j.folder, p)
			if err != nil {
				return "", err
			}
			intended, err := j.intended(look, p, fi, ok)
			if err != nil && !final && ctx.Err() != nil {
				final = true
				continue poll
			}
			if err != nil {
				return "", err
			}
			if intended {
				mine = append(mine, p)
			}
			globals[p] = fi
		}
		superseded := len(mine) < len(required)
		var best int64 = -1
		for _, dev := range trusted {
			has, err := devHas(dev, mine, globals)
			if err != nil {
				return "", err
			}
			if has && superseded {
				// A computer's change won for some path. What is the phone's
				// result elsewhere is on a computer first, since the restore
				// withdraws the phone's copies.
				j.mu.Lock()
				j.progress.Partial = !j.req.Directory && j.req.Kind == "rename" && slices.Contains(mine, j.req.To)
				j.progress.Mine = slices.Clone(mine)
				j.mu.Unlock()
				return "superseded", nil
			}
			if has {
				kept, err := j.keptDirs(r, dev)
				if err != nil {
					return "", err
				}
				if len(kept) > 0 && !final {
					if hasSince[dev].IsZero() {
						hasSince[dev] = time.Now()
					}
					if time.Since(hasSince[dev]) < dirGrace {
						continue
					}
				}
				j.mu.Lock()
				j.progress.ConfirmedBy = dev.String()
				j.progress.BytesDone = j.progress.BytesTotal
				j.progress.KeptDirs = kept
				for _, it := range j.items {
					if it.to == "" {
						continue
					}
					to := globals[it.to]
					result := changeResult{Size: to.Size, fileIdentity: indexedIdentity(to)}
					if j.req.Directory {
						j.progress.Results = append(j.progress.Results, namedResult{Name: it.to, changeResult: result})
					} else {
						j.progress.Result = &result
					}
				}
				j.mu.Unlock()
				return "applied", nil
			}
			if hasTo && in.IsConnectedTo(dev) {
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

// keptDirs lists the old directories whose deletion dev has not announced. One with a
// temporary name has no entry to delete: a computer can keep it, empty.
func (j *changeJob) keptDirs(r *running, dev protocol.DeviceID) ([]string, error) {
	in := r.app.Internals
	var kept []string
	for _, d := range j.oldDirs {
		if stfs.IsTemporary(d) {
			continue
		}
		fi, ok, err := in.GlobalFileInfo(j.folder, d)
		if err != nil {
			return nil, err
		}
		if !ok || !fi.IsDeleted() {
			kept = append(kept, d)
			continue
		}
		avail, err := in.BlockAvailability(j.folder, fi, protocol.BlockInfo{})
		if err != nil {
			return nil, err
		}
		if !slices.ContainsFunc(avail, func(a model.Availability) bool { return a.ID == dev && !a.FromTemporary }) {
			kept = append(kept, d)
		}
	}
	return kept, nil
}

// mineNow lists the paths whose global entry is the phone's result now; none
// when the index cannot be read.
func (j *changeJob) mineNow(r *running) []string {
	var mine []string
	for _, p := range j.required() {
		fi, ok, err := r.app.Internals.GlobalFileInfo(j.folder, p)
		if err != nil {
			return nil
		}
		// Not cut short by a cancel: the app needs the list to go on.
		intended, err := j.intended(context.Background(), p, fi, ok)
		if err != nil {
			return nil
		}
		if intended {
			mine = append(mine, p)
		}
	}
	return mine
}

// intended reports whether the global entry of path p is the phone's result:
// a source deleted, a destination the phone's file with its source's
// content, a new directory present. A retry can find an earlier attempt's
// result, so it does not compare versions.
func (j *changeJob) intended(ctx context.Context, p string, fi protocol.FileInfo, ok bool) (bool, error) {
	it, isFrom := j.item(p)
	switch {
	case !ok:
		return false, nil
	case it == nil:
		return !fi.IsDeleted() && !fi.IsInvalid() && fi.IsDirectory(), nil
	case isFrom:
		return fi.IsDeleted() && !fi.IsInvalid(), nil
	default:
		return it.phonesResult(ctx, fi, j.phones)
	}
}

// phonesResult reports whether fi is a file the phone made with the source's
// content, under any of its device IDs. Its time is the source's or later, see
// toModTime.
func (it *changeItem) phonesResult(ctx context.Context, fi protocol.FileInfo, phones []protocol.ShortID) (bool, error) {
	if globalFileState(fi, true) != "file" || !slices.Contains(phones, fi.ModifiedBy) || fi.ModTime().Before(it.modTime) {
		return false, nil
	}
	return it.hasContentOf(ctx, fi)
}

// restore sets "*" and receive-only, scans, moves a delete's files back,
// removes the copies and ends the journal. When the folder cannot be restored
// Syncthing is stopped, so it announces nothing of the folder, and the files of
// a delete go back all the same; the next start restores the rest from the
// journal. A test hold at the restore stage waits before the copies go; a
// cancel there still removes them.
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
		if err = restoreMoved(j.private, j.moved); err == nil {
			err = removeCopies(root, journal)
		}
	}
	if err == nil {
		err = removeDurable(j.home, journalName)
	}
	if err != nil {
		r.stopApp(svcutil.ExitError)
		j.restoreErr = fmt.Errorf("%w: %w", errRestoreFail, errors.Join(err, restoreMoved(j.private, j.moved)))
		return j.restoreErr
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

// changeDirs is every parent directory of files and explicit, then explicit
// itself: the directories a change unignores.
func changeDirs(files, explicit []string) []string {
	var dirs []string
	seen := map[string]bool{}
	for _, p := range append(slices.Clone(files), explicit...) {
		for _, d := range ancestors(p) {
			if !seen[d] {
				seen[d] = true
				dirs = append(dirs, d)
			}
		}
	}
	for _, d := range explicit {
		if !seen[d] {
			seen[d] = true
			dirs = append(dirs, d)
		}
	}
	return dirs
}

// ignoreLines unignores exactly files and dirs, but nothing else inside
// those directories. Syncthing applies the first matching line, and a line
// for a directory also matches its contents.
func ignoreLines(files, dirs []string) []string {
	var lines []string
	for _, p := range files {
		lines = append(lines, "!/"+escapePattern(p))
	}
	dirs = slices.Clone(dirs)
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
	pattern := b.String()
	// Syncthing trims every line, and a parent directory can end in a space.
	if last, size := utf8.DecodeLastRuneInString(pattern); unicode.IsSpace(last) {
		return pattern[:len(pattern)-size] + "[" + string(last) + "]"
	}
	return pattern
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

// restoreMoved moves each file that is in the folder and not in the library
// back to the library, and syncs the directories of both. It decides from the
// disk alone, so it can run again after a kill at any point. A file in both
// places is a copy, which removeCopies removes. Only the phone's own file goes
// back, from its path or from Syncthing's trash can: when neither has it,
// computers deleted or replaced it, as an update would. One file that cannot go
// back does not keep the others.
func restoreMoved(private string, m movedFiles) error {
	if len(m.Moved) == 0 {
		return nil
	}
	root, err := os.OpenRoot(private)
	if err != nil {
		return err
	}
	defer root.Close()
	var errs []error
	var dirs []string
	sync := func(dir string) {
		if !slices.Contains(dirs, dir) {
			dirs = append(dirs, dir)
		}
	}
	for _, f := range m.Moved {
		source := filepath.FromSlash(f.Source)
		if _, err := root.Lstat(source); err == nil {
			continue
		} else if !isMissing(err) {
			errs = append(errs, err)
			continue
		}
		at, err := f.find(root, filepath.FromSlash(m.Dir))
		if err == nil && at == "" {
			continue
		}
		if err == nil {
			err = root.MkdirAll(filepath.Dir(source), 0o700)
		}
		if err == nil {
			err = root.Chtimes(at, time.Unix(0, f.Time), time.Unix(0, f.Time))
		}
		if err == nil {
			err = root.Rename(at, source)
		}
		if err != nil {
			errs = append(errs, err)
			continue
		}
		sync(filepath.Dir(at))
		// The library directories may have just been made again.
		for d := filepath.Dir(source); ; d = filepath.Dir(d) {
			sync(d)
			if d == "." {
				break
			}
		}
	}
	for _, d := range dirs {
		if err := syncDirectory(root, d); err != nil {
			errs = append(errs, err)
		}
	}
	return errors.Join(errs...)
}

// find returns where in the folder dir the phone's file is: at its path or in
// Syncthing's trash can, or "" when neither holds it. It only reads, so a kill
// during it changes nothing, and once restoreMoved has set the time of the file
// found the next try need not read it again.
func (f movedFile) find(root *os.Root, dir string) (string, error) {
	name := filepath.FromSlash(f.Path)
	var errs []error
	for _, at := range []string{filepath.Join(dir, name), filepath.Join(dir, trashName, name)} {
		if is, err := f.isAt(root, at); err != nil {
			errs = append(errs, err)
		} else if is {
			return at, nil
		}
	}
	return "", errors.Join(errs...)
}

// isAt reports whether at is the phone's file. The size and the time prove it,
// as for Syncthing; with another time, which the trash can sets, the content
// decides. Without a record of that it is an error, and the file stays.
func (f movedFile) isAt(root *os.Root, at string) (bool, error) {
	info, err := root.Lstat(at)
	if isMissing(err) || err == nil && !info.Mode().IsRegular() {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if info.Size() == f.Size && info.ModTime().UnixNano() == f.Time {
		return true, nil
	}
	if f.BlocksHash == "" {
		return false, errors.New("the content of a moved file is not known")
	}
	if info.Size() != f.Size {
		return false, nil
	}
	file, err := root.Open(at)
	if err != nil {
		return false, err
	}
	defer file.Close()
	// The app's own record has the hash of the index, which can keep half or twice
	// the usual block size, see hasContentOf. The journal has the usual one.
	usual := protocol.BlockSize(f.Size)
	for _, blockSize := range []int{usual, usual / 2, usual * 2} {
		if !slices.Contains(protocol.BlockSizes, blockSize) {
			continue
		}
		if _, err := file.Seek(0, io.SeekStart); err != nil {
			return false, err
		}
		hash, err := blocksHashOf(context.Background(), file, blockSize, f.Size)
		if err != nil {
			return false, err
		}
		if hex.EncodeToString(hash) == f.BlocksHash {
			return true, nil
		}
	}
	return false, nil
}

// isMissing reports whether err says that a file is not there, also because a
// computer's file took the name of its directory.
func isMissing(err error) bool {
	return errors.Is(err, fs.ErrNotExist) || errors.Is(err, unix.ENOTDIR)
}

// removeCopies removes what the journal says the bridge may have placed in
// the folder: the files at its paths and its directories while empty,
// deepest first. Symlinks are not followed. With them goes what a pull of a
// computer's file left behind that the switch to send-only cut short, which
// Syncthing itself would keep for a day, and the trash can. A delete's files
// are back in the library by then, see restoreMoved.
func removeCopies(root *os.Root, journal changeJournal) error {
	if err := root.RemoveAll(trashName); err != nil {
		return err
	}
	var names []string
	for _, p := range journal.Paths {
		name := filepath.FromSlash(p)
		names = append(names, name, stfs.TempName(name))
	}
	for _, name := range names {
		info, err := root.Lstat(name)
		if isMissing(err) {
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

// RestoreMoved moves the files that a delete cut short left in the folder back
// to the library, so that the app finds them there before it reads its list of
// files. It needs no configuration and leaves the journal to the next Start.
// home is the engine home. queuedJSON is what the app's own queue says about
// its deletes, [{"dir","moved":[{"path","source","size","time","blocksHash"}]}]
// with dir and source relative to the directory of home and the rest as in the
// journal, left out for a file it has no record of; it stands in for a journal
// that cannot be read, which is still an error. Fails while Syncthing runs.
func RestoreMoved(home, queuedJSON string) (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance != nil {
		return errors.New("Syncthing is running")
	}
	journal, err := readJournal(home)
	if err == nil && journal == nil {
		return nil
	}
	if err == nil {
		return restoreMoved(filepath.Dir(home), journal.movedFiles)
	}
	var queued []movedFiles
	if jerr := json.Unmarshal([]byte(queuedJSON), &queued); jerr != nil {
		return errors.Join(err, jerr)
	}
	for _, m := range queued {
		if merr := m.valid(); merr != nil {
			err = errors.Join(err, merr)
		} else {
			err = errors.Join(err, restoreMoved(filepath.Dir(home), m))
		}
	}
	return err
}

// valid checks that every path stays in the app-private directory.
func (m movedFiles) valid() error {
	if len(m.Moved) == 0 {
		return nil
	}
	if !fs.ValidPath(m.Dir) || m.Dir == "." {
		return fmt.Errorf("change journal: invalid directory %q", m.Dir)
	}
	for _, f := range m.Moved {
		if !fs.ValidPath(f.Path) || f.Path == "." || !fs.ValidPath(f.Source) || f.Source == "." {
			return fmt.Errorf("change journal: invalid move of %q to %q", f.Source, f.Path)
		}
	}
	return nil
}

// readJournal returns the journal of a change cut short, or nil without one.
func readJournal(home string) (*changeJournal, error) {
	data, err := os.ReadFile(filepath.Join(home, journalName))
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("change journal: %w", err)
	}
	var journal changeJournal
	if err := json.Unmarshal(data, &journal); err != nil {
		return nil, fmt.Errorf("change journal: %w", err)
	}
	if journal.Version != 1 && journal.Version != journalVersion || journal.Folder == "" {
		return nil, fmt.Errorf("change journal: unknown version %d or no folder", journal.Version)
	}
	for _, p := range append(slices.Clone(journal.Paths), journal.Dirs...) {
		if !fs.ValidPath(p) || p == "." || !ignoreSafe(p) {
			return nil, fmt.Errorf("change journal: invalid path %q", p)
		}
	}
	if journal.Version == 1 {
		journal.movedFiles = movedFiles{}
	}
	return &journal, journal.valid()
}

// recoverChange runs at start, before Syncthing runs any folder. With a
// journal it moves a delete's files back, sets the folder receive-only, writes
// "*" as its ignores, removes the copies and ends the journal. A journal that
// cannot be read, or a file that cannot go back, fails the start. The renames
// come first: they need no free space, unlike the configuration.
func recoverChange(cfg config.Wrapper, home string) error {
	journal, err := readJournal(home)
	if err != nil || journal == nil {
		return err
	}
	if err := restoreMoved(filepath.Dir(home), journal.movedFiles); err != nil {
		return fmt.Errorf("move the files of a delete back: %w", err)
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
			if err := removeCopies(root, *journal); err != nil {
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
