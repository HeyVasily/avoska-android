//go:build noassets

package engine

// Spike for option A of choose-sync-protocol: the phone folder keeps "*" as
// its only ignore line, so Syncthing receives the index and never pulls, and
// the app downloads selected files itself with Internals.DownloadBlock into a
// directory outside the folder. Findings:
// docs/research/syncthing-block-download-spike.md. The tests run only with
// ENGINE_SPIKE=1 (they need several GB of disk and minutes).

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	mrand "math/rand/v2"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/model"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
)

func spikeOnly(t *testing.T) {
	t.Helper()
	if os.Getenv("ENGINE_SPIKE") != "1" {
		t.Skip("spike test; set ENGINE_SPIKE=1")
	}
}

// puller is the smallest app-side downloader: per block, ask Syncthing which
// connected devices have it, request it with DownloadBlock, check its SHA-256
// against the index and write it at its offset into <dst>.part. A restart
// re-hashes the blocks already in the .part file and fetches only the rest.
type puller struct {
	in       *syncthing.Internals
	workers  int
	requests atomic.Int64
	bytes    atomic.Int64
	mu       sync.Mutex
	perDev   map[protocol.DeviceID]int
}

func newPuller(in *syncthing.Internals) *puller {
	return &puller{in: in, workers: 8, perDev: map[protocol.DeviceID]int{}}
}

type fetchStats struct {
	Blocks  int `json:"blocks"`
	Reused  int `json:"reused"`  // blocks already in the .part file with the right hash
	Fetched int `json:"fetched"` // blocks requested in this call
}

// fetch downloads the global version of name to dst.
func (p *puller) fetch(ctx context.Context, name, dst string) (fetchStats, error) {
	fi, ok, err := p.in.GlobalFileInfo(folderID, name)
	if err != nil || !ok {
		return fetchStats{}, fmt.Errorf("global file %q: ok=%v err=%v", name, ok, err)
	}
	if fi.IsDeleted() || fi.IsInvalid() || fi.IsDirectory() {
		return fetchStats{}, fmt.Errorf("%q is not a downloadable file", name)
	}
	st := fetchStats{Blocks: len(fi.Blocks)}
	if err := os.MkdirAll(filepath.Dir(dst), 0o700); err != nil {
		return st, err
	}
	part := dst + ".part"
	f, err := os.OpenFile(part, os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return st, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return st, err
	}
	existing := info.Size()
	if err := f.Truncate(fi.Size); err != nil {
		return st, err
	}

	// Resume: keep only blocks whose bytes on disk hash to the index hash.
	var need []int
	buf := make([]byte, protocol.MaxBlockSize)
	for i, b := range fi.Blocks {
		if b.Offset+int64(b.Size) <= existing {
			if _, err := f.ReadAt(buf[:b.Size], b.Offset); err == nil && hashMatches(buf[:b.Size], b.Hash) {
				st.Reused++
				continue
			}
		}
		need = append(need, i)
	}

	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	work := make(chan int)
	var wg sync.WaitGroup
	var firstErr error
	var errOnce sync.Once
	var fetched atomic.Int64
	for w := 0; w < p.workers; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range work {
				data, err := p.block(ctx, fi, i)
				if err == nil {
					_, err = f.WriteAt(data, fi.Blocks[i].Offset)
				}
				if err != nil {
					errOnce.Do(func() { firstErr = err; cancel() })
					continue
				}
				fetched.Add(1)
			}
		}()
	}
feed:
	for _, i := range need {
		select {
		case work <- i:
		case <-ctx.Done():
			break feed
		}
	}
	close(work)
	wg.Wait()
	st.Fetched = int(fetched.Load())
	if firstErr != nil {
		return st, firstErr
	}
	if err := ctx.Err(); err != nil {
		return st, err
	}
	if err := f.Sync(); err != nil {
		return st, err
	}
	if err := f.Close(); err != nil {
		return st, err
	}
	if err := os.Chtimes(part, fi.ModTime(), fi.ModTime()); err != nil {
		return st, err
	}
	return st, os.Rename(part, dst)
}

// block fetches block i of fi from the first device that has it and returns
// it only if its hash matches.
func (p *puller) block(ctx context.Context, fi protocol.FileInfo, i int) ([]byte, error) {
	b := fi.Blocks[i]
	avail, err := p.in.BlockAvailability(folderID, fi, b)
	if err != nil {
		return nil, err
	}
	var errs []error
	for _, a := range avail {
		if a.FromTemporary {
			continue
		}
		p.requests.Add(1)
		data, err := p.in.DownloadBlock(ctx, a.ID, folderID, fi.Name, i, b, false)
		if err == nil && !hashMatches(data, b.Hash) {
			err = fmt.Errorf("block %d of %q from %s: hash mismatch", i, fi.Name, a.ID.Short())
		}
		if err != nil {
			errs = append(errs, err)
			continue
		}
		p.bytes.Add(int64(len(data)))
		p.mu.Lock()
		p.perDev[a.ID]++
		p.mu.Unlock()
		return data, nil
	}
	if len(errs) == 0 {
		return nil, fmt.Errorf("block %d of %q: no device has it", i, fi.Name)
	}
	return nil, errors.Join(errs...)
}

// fetchAll downloads names into root, several files at a time.
func (p *puller) fetchAll(ctx context.Context, names []string, root string, parallel int) error {
	sem := make(chan struct{}, parallel)
	var wg sync.WaitGroup
	var mu sync.Mutex
	var errs []error
	for _, name := range names {
		wg.Add(1)
		sem <- struct{}{}
		go func(name string) {
			defer wg.Done()
			defer func() { <-sem }()
			q := &puller{in: p.in, workers: 1, perDev: map[protocol.DeviceID]int{}}
			_, err := q.fetch(ctx, name, filepath.Join(root, filepath.FromSlash(name)))
			p.requests.Add(q.requests.Load())
			p.bytes.Add(q.bytes.Load())
			if err != nil {
				mu.Lock()
				errs = append(errs, err)
				mu.Unlock()
			}
		}(name)
	}
	wg.Wait()
	return errors.Join(errs...)
}

func hashMatches(data, want []byte) bool {
	h := sha256.Sum256(data)
	return bytes.Equal(h[:], want)
}

func (n *node) internals() *syncthing.Internals {
	n.t.Helper()
	if n.emb == nil {
		n.t.Fatalf("%s is not in-process", n.name)
	}
	return n.emb.app.Internals
}

// writeRandomFile writes size bytes of seeded random data and returns their
// SHA-256, without holding the file in memory.
func writeRandomFile(t *testing.T, path string, seed uint64, size int64) string {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	h := sha256.New()
	r := mrand.NewChaCha8([32]byte{byte(seed), byte(seed >> 8), 2})
	if _, err := io.CopyN(io.MultiWriter(f, h), r, size); err != nil {
		t.Fatal(err)
	}
	return hex.EncodeToString(h.Sum(nil))
}

func fileSHA(t *testing.T, path string) string {
	t.Helper()
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		t.Fatal(err)
	}
	return hex.EncodeToString(h.Sum(nil))
}

// phoneFolderFiles lists what is on disk in the phone's synced folder
// besides .stignore: it must stay empty under option A.
func phoneFolderFiles(n *node) []string {
	var out []string
	for name := range walkFiles(n.dir) {
		if name != ".stignore" {
			out = append(out, name)
		}
	}
	sort.Strings(out)
	return out
}

func cpuTime() time.Duration {
	var ru syscall.Rusage
	_ = syscall.Getrusage(syscall.RUSAGE_SELF, &ru)
	return time.Duration(ru.Utime.Nano() + ru.Stime.Nano())
}

// TestSpikeBrowseAndDownload covers items 1 and 2: browsing the computer's
// tree under "*" without pulling, a ~2 GiB file and 1000 tiny files
// downloaded block by block outside the folder.
func TestSpikeBrowseAndDownload(t *testing.T) {
	spikeOnly(t)
	bigSize := int64(envInt("ENGINE_SPIKE_BIG_MIB", 2048)) << 20
	p := newPair(t, pairOpts{})
	bigSum := writeRandomFile(t, p.peer.path("video/big.mkv"), 1, bigSize)
	tiny := map[string][]byte{}
	for i := 0; i < 1000; i++ {
		tiny[fmt.Sprintf("notes/n%04d.txt", i)] = randomData(uint64(100+i), 200+i)
	}
	t0 := time.Now()
	p.peerUpdate(tiny)
	result(t, "computer scan of %d MiB + 1000 tiny files: %v", bigSize>>20, time.Since(t0).Round(time.Millisecond))
	p.waitIndex()
	in := p.phone.internals()

	// Item 1: the tree and file infos are there, the folder stays empty.
	tree, err := in.GlobalTree(folderID, "", -1, false)
	if err != nil {
		t.Fatal(err)
	}
	var count func([]*model.TreeEntry) int
	count = func(es []*model.TreeEntry) int {
		n := 0
		for _, e := range es {
			n += 1 + count(e.Children)
		}
		return n
	}
	if got := count(tree); got != 1003 { // video, notes, big.mkv, 1000 notes
		t.Errorf("GlobalTree has %d entries, want 1003", got)
	}
	fi, ok, err := in.GlobalFileInfo(folderID, "video/big.mkv")
	if err != nil || !ok || fi.Size != bigSize {
		t.Fatalf("GlobalFileInfo: ok=%v err=%v size=%d", ok, err, fi.Size)
	}
	result(t, "browse: GlobalTree %d entries; big.mkv %d blocks of %d KiB; phone folder files %v",
		count(tree), len(fi.Blocks), fi.BlockSize()>>10, phoneFolderFiles(p.phone))
	if got := phoneFolderFiles(p.phone); len(got) != 0 {
		t.Errorf("phone folder has files under \"*\": %v", got)
	}

	// Item 2a: the big file.
	out := t.TempDir()
	pl := newPuller(in)
	cpu0, t0 := cpuTime(), time.Now()
	st, err := pl.fetch(context.Background(), "video/big.mkv", filepath.Join(out, "video/big.mkv"))
	if err != nil {
		t.Fatal(err)
	}
	wall, cpu := time.Since(t0), cpuTime()-cpu0
	if got := fileSHA(t, filepath.Join(out, "video/big.mkv")); got != bigSum {
		t.Errorf("big.mkv content differs: %s != %s", got, bigSum)
	}
	result(t, "big file %d MiB: %d blocks, %d requests, %v wall (%.0f MiB/s), %v CPU in the test process, %d workers",
		bigSize>>20, st.Blocks, pl.requests.Load(), wall.Round(time.Millisecond), float64(bigSize>>20)/wall.Seconds(), cpu.Round(time.Millisecond), pl.workers)
	if st.Fetched != st.Blocks || int(pl.requests.Load()) != st.Blocks {
		t.Errorf("fetched %d blocks with %d requests, want %d", st.Fetched, pl.requests.Load(), st.Blocks)
	}
	// Free the disk early: 2 GiB on each side.
	_ = os.Remove(filepath.Join(out, "video/big.mkv"))

	// Item 2b: 1000 tiny files.
	var names []string
	for name := range tiny {
		names = append(names, name)
	}
	sort.Strings(names)
	pl = newPuller(in)
	t0 = time.Now()
	if err := pl.fetchAll(context.Background(), names, out, 16); err != nil {
		t.Fatal(err)
	}
	wall = time.Since(t0)
	for name, data := range tiny {
		bs, err := os.ReadFile(filepath.Join(out, filepath.FromSlash(name)))
		if err != nil || !bytes.Equal(bs, data) {
			t.Fatalf("%s differs: %v", name, err)
		}
	}
	result(t, "1000 tiny files: %d requests, %v wall, 16 files in parallel", pl.requests.Load(), wall.Round(time.Millisecond))
	if got := phoneFolderFiles(p.phone); len(got) != 0 {
		t.Errorf("phone folder has files after the downloads: %v", got)
	}
	waitFor(t, waitTimeout, "phone folder idle with nothing needed", p.phone.synced)
}

// catalogue is the app's record of downloaded files: global name to local
// path and the BlocksHash of the version it holds.
type catalogue map[string]catEntry

type catEntry struct {
	Path       string
	BlocksHash []byte
	Size       int64
}

// reconcileMoves matches catalogue entries whose name is gone from the
// global index to new global files with the same BlocksHash and size, moves
// the local file and renames the entry. It returns the number of moves and
// of entries left unmatched.
func reconcileMoves(t *testing.T, in *syncthing.Internals, cat catalogue, root string) (moved, unmatched int) {
	t.Helper()
	type key struct {
		hash string
		size int64
	}
	// Candidate new names: global files not in the catalogue.
	cands := map[key][]string{}
	seq, errf := in.AllGlobalFiles(folderID)
	for md := range seq {
		if md.Deleted || md.Type != protocol.FileInfoTypeFile {
			continue
		}
		if _, ok := cat[md.Name]; ok {
			continue
		}
		fi, ok, err := in.GlobalFileInfo(folderID, md.Name)
		if err != nil || !ok {
			t.Fatalf("GlobalFileInfo %s: %v", md.Name, err)
		}
		k := key{string(fi.BlocksHash), fi.Size}
		cands[k] = append(cands[k], md.Name)
	}
	if err := errf(); err != nil {
		t.Fatal(err)
	}
	var have []string
	for name := range cat {
		have = append(have, name)
	}
	sort.Strings(have)
	for _, name := range have {
		e := cat[name]
		fi, ok, err := in.GlobalFileInfo(folderID, name)
		if err != nil {
			t.Fatal(err)
		}
		if ok && !fi.IsDeleted() {
			continue // still there
		}
		k := key{string(e.BlocksHash), e.Size}
		if len(cands[k]) == 0 {
			unmatched++
			continue
		}
		newName := cands[k][0]
		cands[k] = cands[k][1:]
		newPath := filepath.Join(root, filepath.FromSlash(newName))
		if err := os.MkdirAll(filepath.Dir(newPath), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(e.Path, newPath); err != nil {
			t.Fatal(err)
		}
		delete(cat, name)
		cat[newName] = catEntry{Path: newPath, BlocksHash: e.BlocksHash, Size: e.Size}
		moved++
	}
	return moved, unmatched
}

// TestSpikeRenameReuse covers item 3: a folder renamed and moved on the
// computer; the app matches the new index entries to its local copies by
// BlocksHash and moves them, with zero blocks downloaded.
func TestSpikeRenameReuse(t *testing.T) {
	spikeOnly(t)
	files := map[string][]byte{}
	for i := 0; i < 1000; i++ {
		files[fmt.Sprintf("album/small/s%04d.txt", i)] = randomData(uint64(5000+i), 100+i%300)
	}
	files["album/clip.mp4"] = randomData(9, 20<<20)
	p := newPair(t, pairOpts{files: files})
	in := p.phone.internals()
	root := t.TempDir()
	var names []string
	for name := range files {
		names = append(names, name)
	}
	pl := newPuller(in)
	if err := pl.fetchAll(context.Background(), names, root, 16); err != nil {
		t.Fatal(err)
	}
	cat := catalogue{}
	for _, name := range names {
		fi, _, _ := in.GlobalFileInfo(folderID, name)
		cat[name] = catEntry{Path: filepath.Join(root, filepath.FromSlash(name)), BlocksHash: fi.BlocksHash, Size: fi.Size}
	}
	downloads := pl.requests.Load()

	// On the computer: album/ becomes archive/2026/holiday/.
	if err := os.MkdirAll(p.peer.path("archive/2026"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(p.peer.path("album"), p.peer.path("archive/2026/holiday")); err != nil {
		t.Fatal(err)
	}
	t0 := time.Now()
	p.peer.scan()
	p.waitCaughtUp(p.peer.status().Sequence)
	indexTime := time.Since(t0)

	pl.requests.Store(0)
	t0 = time.Now()
	moved, unmatched := reconcileMoves(t, in, cat, root)
	result(t, "rename of a folder with %d files: index on the phone after %v, matched and moved %d local files in %v, %d unmatched, %d block requests (initial download used %d)",
		len(files), indexTime.Round(time.Millisecond), moved, time.Since(t0).Round(time.Millisecond), unmatched, pl.requests.Load(), downloads)
	if moved != len(files) || unmatched != 0 || pl.requests.Load() != 0 {
		t.Errorf("moved %d unmatched %d requests %d", moved, unmatched, pl.requests.Load())
	}
	for name, data := range files {
		newName := "archive/2026/holiday/" + name[len("album/"):]
		bs, err := os.ReadFile(filepath.Join(root, filepath.FromSlash(newName)))
		if err != nil || !bytes.Equal(bs, data) {
			t.Fatalf("%s: %v", newName, err)
		}
	}
	if got := phoneFolderFiles(p.phone); len(got) != 0 {
		t.Errorf("phone folder has files: %v", got)
	}
}

// spikeJob is what the helper hook downloads inside a phone subprocess.
type spikeJob struct {
	Name, Dst, Result string
}

const spikeJobEnv = "ENGINE_SPIKE_JOB"

func init() {
	helperHook = func(e *embedded) {
		var job spikeJob
		if json.Unmarshal([]byte(os.Getenv(spikeJobEnv)), &job) != nil || job.Name == "" {
			return
		}
		in := e.app.Internals
		for !available(in, job.Name) {
			time.Sleep(50 * time.Millisecond)
		}
		pl := newPuller(in)
		pl.workers = 4
		st, err := pl.fetch(context.Background(), job.Name, job.Dst)
		res := map[string]any{"stats": st, "requests": pl.requests.Load()}
		if err != nil {
			res["error"] = err.Error()
		}
		bs, _ := json.Marshal(res)
		_ = os.WriteFile(job.Result, bs, 0o600)
	}
}

// available reports whether a connected device offers the first block of
// name. Right after a start the index is in the database before the peer's
// cluster config is processed; until then BlockAvailability is empty.
func available(in *syncthing.Internals, name string) bool {
	fi, ok, _ := in.GlobalFileInfo(folderID, name)
	if !ok || fi.IsDeleted() || len(fi.Blocks) == 0 {
		return false
	}
	av, _ := in.BlockAvailability(folderID, fi, fi.Blocks[0])
	return len(av) > 0
}

func allocated(path string) int64 {
	var st syscall.Stat_t
	if syscall.Stat(path, &st) != nil {
		return 0
	}
	return st.Blocks * 512
}

// TestSpikeResumeAfterKill covers item 4: the phone downloads inside a
// subprocess that is killed mid-download; after a restart the download
// continues and requests only blocks that are not verified on disk. One
// verified block is also corrupted before the restart and must be fetched
// again.
func TestSpikeResumeAfterKill(t *testing.T) {
	spikeOnly(t)
	const size = 256 << 20
	out := t.TempDir()
	dst := filepath.Join(out, "movie.bin")
	job, _ := json.Marshal(spikeJob{Name: "movie.bin", Dst: dst, Result: filepath.Join(out, "result.json")})
	t.Setenv(spikeJobEnv, string(job))
	p := newPair(t, pairOpts{phoneSubprocess: true, peerCfg: slowPeer(32 << 10)}) // 32 MiB/s
	sum := writeRandomFile(t, p.peer.path("movie.bin"), 3, size)
	p.peer.scan()

	waitFor(t, 2*waitTimeout, "40% of the file on disk", func() bool { return allocated(dst+".part") >= size*4/10 })
	p.phone.kill()
	killedAt := allocated(dst + ".part")
	os.Unsetenv(spikeJobEnv)

	// What a correct resume must fetch: every block whose bytes on disk do
	// not hash right, plus the block corrupted here.
	p.startPhone(false)
	p.waitIndex()
	in := p.phone.internals()
	waitFor(t, waitTimeout, "movie.bin available", func() bool { return available(in, "movie.bin") })
	fi, _, _ := in.GlobalFileInfo(folderID, "movie.bin")
	f, err := os.OpenFile(dst+".part", os.O_RDWR, 0)
	if err != nil {
		t.Fatal(err)
	}
	good := 0
	corrupted := -1
	buf := make([]byte, fi.BlockSize())
	for i, b := range fi.Blocks {
		if _, err := f.ReadAt(buf[:b.Size], b.Offset); err == nil && hashMatches(buf[:b.Size], b.Hash) {
			good++
			if corrupted < 0 {
				corrupted = i
			}
		}
	}
	if corrupted < 0 {
		t.Fatal("no verified block on disk after the kill")
	}
	if _, err := f.WriteAt([]byte("corrupt"), fi.Blocks[corrupted].Offset+100); err != nil {
		t.Fatal(err)
	}
	f.Close()
	good--

	pl := newPuller(in)
	t0 := time.Now()
	st, err := pl.fetch(context.Background(), "movie.bin", dst)
	if err != nil {
		t.Fatal(err)
	}
	if got := fileSHA(t, dst); got != sum {
		t.Errorf("content differs after resume")
	}
	result(t, "%d MiB, %d blocks; killed with %.0f MiB allocated in .part; after restart %d blocks verified and reused, %d fetched with %d requests in %v (one verified block corrupted on purpose)",
		size>>20, st.Blocks, mib(uint64(killedAt)), st.Reused, st.Fetched, pl.requests.Load(), time.Since(t0).Round(time.Millisecond))
	if st.Reused != good || st.Fetched != st.Blocks-good || int(pl.requests.Load()) != st.Fetched {
		t.Errorf("reused %d (want %d), fetched %d (want %d), requests %d", st.Reused, good, st.Fetched, st.Blocks-good, pl.requests.Load())
	}
}

// share is one device a folder is shared with; a password makes the device
// untrusted, so it gets only encrypted data.
type share struct {
	peer     *node
	password string
}

func (n *node) configure(typ config.FolderType, shares []share, mod func(*config.Configuration, *config.FolderConfiguration)) {
	n.t.Helper()
	var peers []*node
	for _, s := range shares {
		peers = append(peers, s.peer)
	}
	cfg := n.baseConfig(peers...)
	f := n.folderConfig(&cfg, typ, peers...)
	for _, s := range shares {
		if s.password == "" {
			continue
		}
		d, _, _ := cfg.Device(s.peer.id)
		d.Untrusted = true
		cfg.SetDevice(d)
		for i := range f.Devices {
			if f.Devices[i].DeviceID == s.peer.id {
				f.Devices[i].EncryptionPassword = s.password
			}
		}
	}
	if mod != nil {
		mod(&cfg, f)
	}
	n.writeConfig(cfg)
}

// startStarPhone starts the phone in process the way newPair does: paused,
// "*", unpaused.
func startStarPhone(phone *node) {
	phone.t.Helper()
	phone.startInProcess()
	phone.setIgnores([]string{"*"})
	phone.patchFolder(map[string]any{"paused": false})
}

func phonePrefs(_ *config.Configuration, f *config.FolderConfiguration) {
	f.Paused = true
	f.IgnorePerms = true
	f.MaxConflicts = 0
}

// TestSpikeServerPeer covers item 5: the computer is off and the phone,
// started fresh, gets the index and the file from an always-on server peer,
// (a) trusted with a plain copy, (b) untrusted with receive-encrypted data.
func TestSpikeServerPeer(t *testing.T) {
	spikeOnly(t)
	for _, mode := range []string{"trusted", "untrusted"} {
		t.Run(mode, func(t *testing.T) {
			const password = "folder-password-for-the-server"
			pw := ""
			serverType := config.FolderTypeReceiveOnly
			if mode == "untrusted" {
				pw = password
				serverType = config.FolderTypeReceiveEncrypted
			}
			computer, server, phone := newNode(t, "computer"), newNode(t, "server"), newNode(t, "phone")
			files := map[string][]byte{"film/a.mkv": randomData(21, 48<<20), "film/b.srt": randomData(22, 3000)}
			for name, data := range files {
				computer.writeFile(name, data)
			}
			computer.configure(config.FolderTypeSendReceive, []share{{server, pw}, {phone, ""}}, nil)
			server.configure(serverType, []share{{computer, ""}, {phone, ""}}, nil)
			phone.configure(config.FolderTypeReceiveOnly, []share{{computer, ""}, {server, pw}}, phonePrefs)

			computer.startSubprocess()
			computer.scan()
			server.startSubprocess()
			want := computer.status()
			waitFor(t, 2*waitTimeout, "server has the computer's data", func() bool {
				c := computer.completionOf(server)
				return c.Completion == 100 && c.NeedItems == 0 && c.RemoteState == "valid"
			})
			computer.stop()
			result(t, "server %s folder: %v on disk", serverType, walkFilesCount(server.dir))

			startStarPhone(phone)
			waitFor(t, waitTimeout, "phone connected to the server", func() bool { return phone.connectedTo(server) })
			in := phone.internals()
			waitFor(t, waitTimeout, "phone has the index from the server", func() bool {
				var s folderStatus
				return phone.do("GET", "/rest/db/status?folder="+folderID, nil, &s) == nil && s.GlobalFiles == want.LocalFiles
			})
			if phone.connectedTo(computer) {
				t.Fatal("phone is connected to the computer")
			}
			fi, ok, _ := in.GlobalFileInfo(folderID, "film/a.mkv")
			if !ok {
				t.Fatal("no global entry for film/a.mkv")
			}
			av, _ := in.BlockAvailability(folderID, fi, fi.Blocks[0])
			root := t.TempDir()
			pl := newPuller(in)
			t0 := time.Now()
			var errs []error
			for name, data := range files {
				dst := filepath.Join(root, filepath.FromSlash(name))
				if _, err := pl.fetch(context.Background(), name, dst); err != nil {
					errs = append(errs, err)
					continue
				}
				if bs, _ := os.ReadFile(dst); !bytes.Equal(bs, data) {
					errs = append(errs, fmt.Errorf("%s differs", name))
				}
			}
			result(t, "%s server: phone sees names in plain text (%s, %d blocks), availability %v; download %d requests, %v, from %v; errors %v",
				mode, fi.Name, len(fi.Blocks), devNames(av, computer, server), pl.requests.Load(), time.Since(t0).Round(time.Millisecond), perDevNames(pl.perDev, computer, server), errs)
			if len(errs) > 0 {
				t.Error(errors.Join(errs...))
			}
			if got := phoneFolderFiles(phone); len(got) != 0 {
				t.Errorf("phone folder has files: %v", got)
			}
		})
	}
}

// waitCaughtUp waits until the phone holds the computer's index up to seq.
func (p *pair) waitCaughtUp(seq int64) {
	p.phone.t.Helper()
	waitFor(p.phone.t, 4*waitTimeout, "phone has the computer's index up to its sequence", func() bool {
		var c completion
		err := p.phone.do("GET", "/rest/db/completion?folder="+folderID+"&device="+p.peer.id.String(), nil, &c)
		return err == nil && c.Sequence >= seq
	})
}

func walkFilesCount(dir string) int { return len(walkFiles(dir)) }

func nameOf(id protocol.DeviceID, nodes ...*node) string {
	for _, n := range nodes {
		if n.id == id {
			return n.name
		}
	}
	return id.Short().String()
}

func devNames(av []model.Availability, nodes ...*node) []string {
	var out []string
	for _, a := range av {
		out = append(out, fmt.Sprintf("%s(fromTemporary=%v)", nameOf(a.ID, nodes...), a.FromTemporary))
	}
	return out
}

func perDevNames(m map[protocol.DeviceID]int, nodes ...*node) map[string]int {
	out := map[string]int{}
	for id, n := range m {
		out[nameOf(id, nodes...)] = n
	}
	return out
}
