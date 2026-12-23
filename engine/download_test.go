//go:build noassets

package engine

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/protocol"
)

func (n *node) bridgeNetwork() string {
	return fmt.Sprintf(`{"listenAddresses":["tcp://%s"],"discoveryServers":[]}`, n.bepAddr)
}

func (n *node) startBridge() {
	n.t.Helper()
	if err := bridge.Start(n.home, n.bridgeNetwork(), ""); err != nil {
		n.t.Fatal(err)
	}
	n.usingBridge = true
	n.apiAddr, n.apiKey = bridge.APIAddress(), bridge.APIKey()
	n.waitAPI()
}

func (n *node) downloadTempDir() string {
	n.t.Helper()
	root, err := os.MkdirTemp(filepath.Dir(n.home), "downloads-")
	if err != nil {
		n.t.Fatal(err)
	}
	return root
}

type bridgeFileInfo struct {
	Size       int64
	ModTime    time.Time
	BlocksHash string
	BlockCount int
}

type bridgeProgress struct {
	State      string
	Error      string
	Reason     string
	BytesDone  int64
	BytesTotal int64
	Files      []struct {
		Name          string
		BlocksHash    string
		ModTime       time.Time
		Version       string
		BytesDone     int64
		BytesTotal    int64
		BlocksReused  int
		BlocksFetched int
		Completed     bool
	}
}

func decodeBridge[T any](t *testing.T, data string, err error) T {
	t.Helper()
	var value T
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal([]byte(data), &value); err != nil {
		t.Fatal(err)
	}
	return value
}

func startDownload(t *testing.T, root string, names ...string) string {
	t.Helper()
	id, err := bridge.StartDownload(folderID, jsonNames(t, names...), root)
	if err != nil {
		t.Fatal(err)
	}
	return id
}

func readProgress(t *testing.T, id string) bridgeProgress {
	t.Helper()
	data, err := bridge.DownloadProgress(id)
	return decodeBridge[bridgeProgress](t, data, err)
}

func finishedDownload(t *testing.T, id string) bridgeProgress {
	t.Helper()
	var progress bridgeProgress
	waitFor(t, waitTimeout, "download to finish", func() bool {
		progress = readProgress(t, id)
		return progress.State != "running"
	})
	if progress.State != "completed" || progress.BytesDone != progress.BytesTotal {
		t.Fatalf("download: %+v", progress)
	}
	return progress
}

func assertFile(t *testing.T, root, name string, want []byte) {
	t.Helper()
	path := filepath.Join(root, name)
	got, err := os.ReadFile(path)
	if err != nil || !bytes.Equal(got, want) {
		t.Fatalf("%s: got %d bytes, want %d with matching contents, read error %v", name, len(got), len(want), err)
	}
	part, bitmap := stagedFiles(root, name)
	for _, artifact := range []string{part, bitmap, bitmap + ".tmp"} {
		if _, err := os.Stat(artifact); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("%s after completion: %v", artifact, err)
		}
	}
}

func stagedFiles(root, name string) (part, bitmap string) {
	targetKey := sha256.Sum256([]byte(root))
	fileKey := sha256.Sum256([]byte(folderID + "\x00" + name))
	dir := filepath.Join(filepath.Dir(root), fmt.Sprintf(".avoska-parts-%x", targetKey))
	base := filepath.Join(dir, fmt.Sprintf("%x", fileKey))
	return base + ".part", base + ".bitmap"
}

func assertOnlyIgnore(t *testing.T, phone *node) {
	t.Helper()
	files := walkFiles(phone.dir)
	ignore, err := os.ReadFile(phone.path(".stignore"))
	if err != nil || string(bytes.TrimSpace(ignore)) != "*" || len(files) != 1 {
		t.Fatalf("Syncthing folder has %v; ignore %q, err %v", files, ignore, err)
	}
}

func newBridgeIndexPair(t *testing.T, files map[string][]byte) *pair {
	t.Helper()
	opts := bridgeIndexPairOpts(files)
	configure := opts.phoneCfg
	opts.phoneCfg = func(cfg *config.Configuration, folder *config.FolderConfiguration) {
		configure(cfg, folder)
		device, _, _ := cfg.Device(folder.Devices[0].DeviceID)
		device.Paused = true
		cfg.SetDevice(device)
	}
	// Unpausing a folder sends ClusterConfig to connected peers. Enable the
	// device afterwards so this cannot race with the initial connection's
	// ClusterConfig and cause two full indexes to arrive during assertions.
	p := newPairWithPhonePaused(t, opts)
	p.phone.patchFolder(map[string]any{"paused": false})
	if err := p.phone.do("PATCH", "/rest/config/devices/"+p.peer.id.String(), map[string]bool{"paused": false}, nil); err != nil {
		t.Fatal(err)
	}
	p.waitIndex()
	return p
}

func bridgeIndexPairOpts(files map[string][]byte) pairOpts {
	return pairOpts{
		files: files, phoneBridge: true,
		// Use one phone-initiated index stream for this fixture. A second
		// full index can temporarily clear the rows this test just browsed.
		phoneCfg: func(cfg *config.Configuration, folder *config.FolderConfiguration) {
			device, _, _ := cfg.Device(folder.Devices[0].DeviceID)
			device.RawNumConnections = 1
			cfg.SetDevice(device)
		},
		peerCfg: func(cfg *config.Configuration, folder *config.FolderConfiguration) {
			device, _, _ := cfg.Device(folder.Devices[0].DeviceID)
			device.Addresses = []string{"dynamic"}
			cfg.SetDevice(device)
		},
	}
}

// Port of the spike's browse and download cases through the shipped bridge.
func TestBridgeBrowseAndDownload(t *testing.T) {
	files := map[string][]byte{"video/big.mkv": randomData(1, 32<<20), "video/series/empty": {}}
	for i := 0; i < 128; i++ {
		files[fmt.Sprintf("notes/n%03d.txt", i)] = randomData(uint64(i+2), 200+i)
	}
	p := newBridgeIndexPair(t, files)
	assertOnlyIgnore(t, p.phone)

	type treeEntry struct {
		Name     string
		Children []json.RawMessage
	}
	data, err := bridge.GlobalTree(folderID, "", 0)
	tree := decodeBridge[[]treeEntry](t, data, err)
	if len(tree) != 2 || tree[0].Name != "notes" || tree[1].Name != "video" ||
		len(tree[0].Children)+len(tree[1].Children) != 0 {
		t.Fatalf("root tree: %+v", tree)
	}
	data, err = bridge.GlobalTree(folderID, "video", 0)
	tree = decodeBridge[[]treeEntry](t, data, err)
	if len(tree) != 2 || tree[0].Name != "big.mkv" || tree[1].Name != "series" {
		t.Fatalf("video tree: %+v", tree)
	}
	data, err = bridge.GlobalTree(folderID, "", -1)
	tree = decodeBridge[[]treeEntry](t, data, err)
	if len(tree) != 2 || len(tree[0].Children) != 128 || len(tree[1].Children) != 2 {
		t.Fatalf("recursive tree: %+v", tree)
	}
	series := decodeBridge[treeEntry](t, string(tree[1].Children[1]), nil)
	if series.Name != "series" || len(series.Children) != 1 {
		t.Fatalf("nested tree: %+v", series)
	}

	data, err = bridge.FileInfo(folderID, "video/big.mkv")
	info := decodeBridge[bridgeFileInfo](t, data, err)
	if info.Size != 32<<20 || len(info.BlocksHash) != 64 || info.BlockCount < 8 {
		t.Fatalf("file info: %+v", info)
	}
	root := p.phone.downloadTempDir()
	for _, names := range []string{`["../escape"]`, `["video"]`, `["video/big.mkv","not-indexed"]`} {
		if _, err := bridge.StartDownload(folderID, names, root); err == nil {
			t.Fatalf("invalid or partial-index download list %s succeeded", names)
		}
	}
	if entries, err := os.ReadDir(root); err != nil || len(entries) != 0 {
		t.Fatalf("a rejected job wrote files: %v %v", entries, err)
	}
	if _, err := bridge.StartDownload(folderID, `["video/big.mkv"]`, p.phone.dir); err == nil {
		t.Fatal("download target inside the synced folder was accepted")
	}
	if err := os.Symlink(t.TempDir(), filepath.Join(root, "video")); err != nil {
		t.Fatal(err)
	}
	id := startDownload(t, root, "video/big.mkv")
	var rejected bridgeProgress
	waitFor(t, waitTimeout, "symlink destination to be rejected", func() bool {
		rejected = readProgress(t, id)
		return rejected.State != "running"
	})
	if rejected.State != "failed" || !strings.Contains(rejected.Error, "download directory is not a real directory") {
		t.Fatalf("symlink destination: %+v", rejected)
	}

	root = p.phone.downloadTempDir()
	pd := finishedDownload(t, startDownload(t, root, "video/big.mkv"))
	if got := pd.Files[0]; got.BlocksReused != 0 || got.BlocksFetched != info.BlockCount || !got.Completed {
		t.Fatalf("large file progress: %+v", got)
	}
	assertFile(t, root, "video/big.mkv", files["video/big.mkv"])
	st, err := os.Stat(filepath.Join(root, "video/big.mkv"))
	if err != nil || !st.ModTime().Equal(info.ModTime) {
		t.Fatalf("modification time: %v, want %v (%v)", st, info.ModTime, err)
	}

	pd = finishedDownload(t, startDownload(t, root, "video/big.mkv"))
	if got := pd.Files[0]; got.BlocksReused != info.BlockCount || got.BlocksFetched != 0 || !got.Completed {
		t.Fatalf("restarted job requested an already published file: %+v", got)
	}

	var names []string
	for name := range files {
		if name != "video/big.mkv" {
			names = append(names, name)
		}
	}
	pd = finishedDownload(t, startDownload(t, root, names...))
	if len(pd.Files) != 129 {
		t.Fatalf("downloaded %d small files", len(pd.Files))
	}
	var total int64
	for _, file := range pd.Files {
		data := files[file.Name]
		total += int64(len(data))
		if !file.Completed || file.BytesDone != int64(len(data)) || file.BytesTotal != file.BytesDone {
			t.Fatalf("small file progress: %+v", file)
		}
		assertFile(t, root, file.Name, data)
	}
	if pd.BytesTotal != total {
		t.Fatalf("job total %d, want %d", pd.BytesTotal, total)
	}
	waitFor(t, waitTimeout, "folder idle under *", p.phone.synced)
	assertOnlyIgnore(t, p.phone)
}

func TestBridgeStagingNames(t *testing.T) {
	longName := "footage.part/" + strings.Repeat("x", 255)
	files := map[string][]byte{
		longName:           []byte("a maximum-length filename"),
		"clip":             []byte("clip bytes"),
		"clip.part":        []byte("published file with a part suffix"),
		"clip.part.bitmap": []byte("published file with a bitmap suffix"),
	}
	p := newPair(t, pairOpts{files: files, phoneBridge: true})
	root := filepath.Join(p.phone.downloadTempDir(), "new", "output")
	finishedDownload(t, startDownload(t, root, "clip", "clip.part", "clip.part.bitmap", longName))
	for name, content := range files {
		assertFile(t, root, name, content)
	}
}

// TestBridgeUnusualNames: names that are valid on the phone's filesystem but
// easy to mangle are published byte-for-byte under their indexed names.
func TestBridgeUnusualNames(t *testing.T) {
	files := map[string][]byte{
		"trailing space ":        []byte("trailing space"),
		" leading space":         []byte("leading space"),
		"new\nline":              []byte("newline"),
		"tab\there":              []byte("tab"),
		"Case.txt":               []byte("upper case"),
		"case.txt":               []byte("lower case"),
		"dir with space /f.txt":  []byte("directory with a trailing space"),
		"pattern [x] {y} *?.txt": []byte("pattern characters"),
	}
	names := make([]string, 0, len(files))
	for name := range files {
		names = append(names, name)
	}
	p := newPair(t, pairOpts{files: files, phoneBridge: true})
	root := filepath.Join(p.phone.downloadTempDir(), "unusual")
	pd := finishedDownload(t, startDownload(t, root, names...))
	if len(pd.Files) != len(files) {
		t.Fatalf("downloaded %d files, want %d: %+v", len(pd.Files), len(files), pd.Files)
	}
	for name, content := range files {
		assertFile(t, root, name, content)
	}
}

func TestBridgeDeduplicatesIndexedNames(t *testing.T) {
	const nfc, nfd = "Caf\u00e9.txt", "Cafe\u0301.txt"
	data := []byte("one indexed file")
	p := newBridgeIndexPair(t, map[string][]byte{nfc: data})
	root := p.phone.downloadTempDir()
	pd := finishedDownload(t, startDownload(t, root, nfd, nfc))
	if len(pd.Files) != 1 || pd.Files[0].Name != nfc || pd.BytesDone != int64(len(data)) {
		t.Fatalf("Unicode aliases did not produce one indexed file: %+v", pd)
	}
	assertFile(t, root, nfc, data)
	if _, err := os.Stat(filepath.Join(root, nfd)); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("decomposed path was also published: %v", err)
	}
}

func TestBridgeRejectsTargetsOutsideAppBase(t *testing.T) {
	p := newBridgeIndexPair(t, map[string][]byte{"movie": []byte("indexed content")})
	outside := t.TempDir()
	link := filepath.Join(p.phone.downloadTempDir(), "outside")
	if err := os.Symlink(outside, link); err != nil {
		t.Fatal(err)
	}
	for _, target := range []string{filepath.Join(outside, "target"), filepath.Join(link, "target")} {
		const want = "inside the app-private directory containing the engine home"
		if _, err := bridge.StartDownload(folderID, `["movie"]`, target); err == nil || !strings.Contains(err.Error(), want) {
			t.Fatalf("outside target %q returned %v", target, err)
		}
		if _, err := bridge.StagedBytes(target); err == nil || !strings.Contains(err.Error(), want) {
			t.Fatalf("StagedBytes(%q) returned %v", target, err)
		}
	}
	if entries, err := os.ReadDir(outside); err != nil || len(entries) != 0 {
		t.Fatalf("rejected target left directory entries: %v, %v", entries, err)
	}
}

// slowPeer limits even loopback transfers so tests can interrupt an active download.
func slowPeer(kibps int) func(*config.Configuration, *config.FolderConfiguration) {
	return func(c *config.Configuration, _ *config.FolderConfiguration) {
		c.Options.MaxSendKbps = kibps
		c.Options.LimitBandwidthInLan = true
	}
}

func TestBridgeCancelDownload(t *testing.T) {
	const name = "movie.mkv"
	data := randomData(2, 16<<20)
	p := newPair(t, pairOpts{files: map[string][]byte{name: data}, phoneBridge: true, peerCfg: slowPeer(2 << 10)})
	root := p.phone.downloadTempDir()
	missing := filepath.Join(root, "future", "target")
	assertStagedBytes(t, missing, 0)
	if _, err := os.Stat(missing); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("StagedBytes created the missing target: %v", err)
	}
	assertStagedBytes(t, root, 0)
	dst := filepath.Join(root, name)
	id := startDownload(t, root, name)
	waitFor(t, waitTimeout, "a checkpoint before cancellation", func() bool {
		progress := readProgress(t, id)
		return progress.BytesDone > 0 && progress.BytesDone < progress.BytesTotal
	})
	if _, err := bridge.StartDownload(folderID, `["movie.mkv"]`, root); err == nil {
		t.Fatal("a second job started while the first was running")
	}
	if got := readStagedFiles(t, root); len(got) != 1 || got[0].Name != name || !got[0].Busy {
		t.Fatalf("running part listed as %+v", got)
	}
	if out, err := bridge.DiscardStaged(root, folderID, `["movie.mkv"]`, true); err != nil || out != `{"freedBytes":0,"busy":["movie.mkv"]}` {
		t.Fatalf("discard of a running part returned %s, %v", out, err)
	}
	if err := bridge.CancelDownload(id); err != nil {
		t.Fatal(err)
	}
	if got := readStagedFiles(t, root); len(got) != 1 || got[0].Name != name || got[0].Folder != folderID || got[0].Busy {
		t.Fatalf("cancelled part listed as %+v", got)
	}
	progress := readProgress(t, id)
	if progress.State != "cancelled" || progress.Reason != "" || progress.BytesDone <= 0 || progress.BytesDone >= int64(len(data)) {
		t.Fatalf("cancelled download: %+v", progress)
	}
	if err := bridge.CancelDownload(id); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(dst); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("cancelled download published the final file: %v", err)
	}
	partPath, bitmapPath := stagedFiles(root, name)
	var allocated int64
	for _, path := range []string{partPath, bitmapPath} {
		info, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		allocated += int64(info.Sys().(*syscall.Stat_t).Blocks) * 512
	}
	if allocated < progress.BytesDone {
		t.Fatalf("expected allocated blocks for %d checkpointed bytes, got %d", progress.BytesDone, allocated)
	}
	assertStagedBytes(t, root, allocated)
	bits := readBitmap(t, bitmapPath)
	blockSize := protocol.BlockSize(int64(len(data)))
	part, err := os.ReadFile(partPath)
	if err != nil {
		t.Fatal(err)
	}
	var checked int64
	for i, start := 0, 0; start < len(data); i, start = i+1, start+blockSize {
		if !hasBit(bits, i) {
			continue
		}
		end := min(start+blockSize, len(data))
		if end > len(part) || !bytes.Equal(part[start:end], data[start:end]) {
			t.Fatalf("marked block %d has incorrect content", i)
		}
		checked += int64(end - start)
	}
	if checked != progress.BytesDone {
		t.Fatalf("checkpoint has %d bytes, progress has %d", checked, progress.BytesDone)
	}
	finished := finishedDownload(t, startDownload(t, root, name))
	if got := finished.Files[0].BlocksReused; got != int(checked)/blockSize {
		t.Fatalf("reused %d blocks, want %d", got, checked/int64(blockSize))
	}
	assertFile(t, root, name, data)
	assertStagedBytes(t, root, 0)
	assertOnlyIgnore(t, p.phone)
}

type stagedEntry struct {
	Folder string `json:"folder"`
	Name   string `json:"name"`
	Bytes  int64  `json:"bytes"`
	Busy   bool   `json:"busy"`
}

func readStagedFiles(t *testing.T, root string) []stagedEntry {
	t.Helper()
	raw, err := bridge.StagedFiles(root)
	if err != nil {
		t.Fatal(err)
	}
	var files []stagedEntry
	if err := json.Unmarshal([]byte(raw), &files); err != nil {
		t.Fatal(err)
	}
	return files
}

func assertStagedBytes(t *testing.T, root string, want int64) {
	t.Helper()
	got, err := bridge.StagedBytes(root)
	if err != nil || got != strconv.FormatInt(want, 10) {
		t.Fatalf("StagedBytes(%q) = %q, %v; want %d", root, got, err, want)
	}
}

func TestBridgeDownloadDeletedFile(t *testing.T) {
	const name = "movie"
	data := randomData(3, 16<<20)
	opts := bridgeIndexPairOpts(map[string][]byte{name: data})
	peerCfg := opts.peerCfg
	opts.peerCfg = func(cfg *config.Configuration, folder *config.FolderConfiguration) {
		peerCfg(cfg, folder)
		slowPeer(2<<10)(cfg, folder)
	}
	p := newPair(t, opts)
	root := p.phone.downloadTempDir()
	indexed := readGlobalFiles(t, `["movie"]`)[0]
	id := startDownload(t, root, name)
	waitFor(t, waitTimeout, "download to checkpoint before deletion", func() bool {
		progress := readProgress(t, id)
		return progress.State == "running" && progress.BytesDone > 0 && progress.BytesDone < progress.BytesTotal
	})
	if err := os.Remove(p.peer.path(name)); err != nil {
		t.Fatal(err)
	}
	p.peer.scan()
	var failed bridgeProgress
	waitFor(t, waitTimeout, "download to fail after deletion", func() bool {
		failed = readProgress(t, id)
		return failed.State != "running"
	})
	if failed.State != "failed" || failed.Reason != "index-changed" || failed.Error == "" || failed.Files[0].Completed {
		t.Fatalf("download after deletion: %+v", failed)
	}
	assertPinnedIdentity(t, failed, indexed)
	if deleted := readGlobalFiles(t, `["movie"]`)[0]; deleted.State != "deleted" || deleted.Version == indexed.Version {
		t.Fatalf("deletion did not produce a new tombstone: %+v", deleted)
	}
	if _, err := os.Stat(filepath.Join(root, name)); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("deleted download published a file: %v", err)
	}
}

func TestBridgeDownloadReplacesPublishedVersion(t *testing.T) {
	const name = "movie"
	initial := []byte("first version")
	p := newPair(t, pairOpts{files: map[string][]byte{name: initial}, phoneBridge: true, peerCfg: slowPeer(2 << 10)})
	root := p.phone.downloadTempDir()
	old := readGlobalFiles(t, `["movie"]`)[0]
	assertPinnedIdentity(t, finishedDownload(t, startDownload(t, root, name)), old)
	assertFile(t, root, name, initial)

	update := randomData(4, 4<<20)
	p.peerUpdate(map[string][]byte{name: update})
	var latest globalFile
	waitFor(t, waitTimeout, "updated global file", func() bool {
		latest = readGlobalFiles(t, `["movie"]`)[0]
		return latest.State == "file" && latest.Size == int64(len(update))
	})
	if latest.Version == old.Version || latest.BlocksHash == old.BlocksHash {
		t.Fatalf("update did not change indexed identity: %+v, %+v", old, latest)
	}
	id := startDownload(t, root, name)
	waitFor(t, waitTimeout, "update to checkpoint before publication", func() bool {
		progress := readProgress(t, id)
		return progress.State == "running" && progress.BytesDone > 0 && progress.BytesDone < progress.BytesTotal
	})
	dst := filepath.Join(root, name)
	openOld, err := os.Open(dst)
	if err != nil {
		t.Fatal(err)
	}
	defer openOld.Close()
	if got, err := os.ReadFile(dst); err != nil || !bytes.Equal(got, initial) {
		t.Fatalf("previous version was unreadable during update: got %d bytes, %v", len(got), err)
	}
	assertPinnedIdentity(t, finishedDownload(t, id), latest)
	assertFile(t, root, name, update)
	got := make([]byte, len(initial))
	if _, err := openOld.ReadAt(got, 0); err != nil || !bytes.Equal(got, initial) {
		t.Fatalf("publication changed the open previous copy: %q, %v", got, err)
	}
}

func assertPinnedIdentity(t *testing.T, progress bridgeProgress, indexed globalFile) {
	t.Helper()
	got := progress.Files[0]
	if got.Name != indexed.Name || got.BytesTotal != indexed.Size || got.BlocksHash != indexed.BlocksHash ||
		got.Version != indexed.Version || !got.ModTime.Equal(indexed.ModTime) {
		t.Fatalf("progress identity %+v does not match pinned index entry %+v", got, indexed)
	}
}

func readBitmap(t *testing.T, path string) []byte {
	t.Helper()
	data, err := os.ReadFile(path)
	value := decodeBridge[struct{ Bits []byte }](t, string(data), err)
	if len(value.Bits) == 0 {
		t.Fatal("checkpoint has no bitmap")
	}
	return value.Bits
}

func hasBit(bits []byte, i int) bool {
	return bits[i/8]&(1<<uint(i%8)) != 0
}

const downloadChildEnv = "ENGINE_BRIDGE_DOWNLOAD_CHILD"

type downloadChild struct {
	Home, Network, Root, Name string
}

func TestBridgeDownloadChild(t *testing.T) {
	data := os.Getenv(downloadChildEnv)
	if data == "" {
		t.Skip("subprocess entry point")
	}
	job := decodeBridge[downloadChild](t, data, nil)
	if err := bridge.Start(job.Home, job.Network, ""); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = bridge.Stop() })
	finishedDownload(t, startDownload(t, job.Root, job.Name))
}

func TestBridgeResumeAfterKill(t *testing.T) {
	const name = "movie.mkv"
	data := randomData(3, 32<<20)
	p := newPair(t, pairOpts{files: map[string][]byte{name: data}, phoneBridge: true, peerCfg: slowPeer(4 << 10)})
	p.phone.stop()
	p.peer.stop()
	root := p.phone.downloadTempDir()
	partPath, bitmapPath := stagedFiles(root, name)
	job, err := json.Marshal(downloadChild{p.phone.home, p.phone.bridgeNetwork(), root, name})
	if err != nil {
		t.Fatal(err)
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	child := exec.Command(exe, "-test.run=^TestBridgeDownloadChild$")
	child.Env = append(os.Environ(), downloadChildEnv+"="+string(job))
	child.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	log, err := os.Create(filepath.Join(t.TempDir(), "child.log"))
	if err != nil {
		t.Fatal(err)
	}
	defer log.Close()
	child.Stdout, child.Stderr = log, log
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	exited := make(chan struct{})
	go func() {
		_ = child.Wait()
		close(exited)
	}()
	defer func() {
		_ = child.Process.Kill()
		<-exited
	}()
	waitFor(t, waitTimeout, "child waits with the peer off", func() bool {
		select {
		case <-exited:
			output, _ := os.ReadFile(log.Name())
			t.Fatalf("download child exited: %s", output)
		default:
		}
		// Before any peer is available there need not be a part or bitmap.
		_, err := os.Stat(filepath.Dir(bitmapPath))
		return err == nil
	})
	p.peer.startSubprocess()
	waitFor(t, waitTimeout, "child makes a durable checkpoint", func() bool {
		if _, err := os.Stat(bitmapPath); errors.Is(err, os.ErrNotExist) {
			return false
		}
		for _, b := range readBitmap(t, bitmapPath) {
			if b != 0 {
				return true
			}
		}
		return false
	})
	if err := child.Process.Kill(); err != nil {
		t.Fatal(err)
	}
	<-exited
	p.peer.stop()

	part, err := os.ReadFile(partPath)
	if err != nil {
		t.Fatal(err)
	}
	blocks := protocol.BlockSize(int64(len(data)))
	good, corruptAt := 0, -1
	bits := readBitmap(t, bitmapPath)
	for i, start := 0, 0; start+blocks <= len(part); i, start = i+1, start+blocks {
		if bytes.Equal(part[start:start+blocks], data[start:start+blocks]) {
			good++
			if corruptAt < 0 && hasBit(bits, i) {
				corruptAt = start
			}
		}
	}
	if corruptAt < 0 {
		t.Fatal("no checkpointed block after SIGKILL")
	}
	// Settle the interrupted batch with the peer still off. The subsequent
	// external edit is tested against a clean checkpoint.
	p.phone.startBridge()
	id := startDownload(t, root, name)
	waitFor(t, waitTimeout, "resume has rechecked existing blocks while peer is still off", func() bool {
		progress := readProgress(t, id)
		if progress.State != "running" {
			t.Fatalf("waiting download ended prematurely: %+v", progress)
		}
		return progress.Files[0].BlocksReused == good
	})
	if err := bridge.CancelDownload(id); err != nil {
		t.Fatal(err)
	}
	f, err := os.OpenFile(partPath, os.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	_, err = f.WriteAt([]byte{data[corruptAt] ^ 0xff}, int64(corruptAt))
	closeErr := f.Close()
	if err != nil || closeErr != nil {
		t.Fatalf("corrupt checkpointed block: %v, close: %v", err, closeErr)
	}
	good--
	id = startDownload(t, root, name)
	waitFor(t, waitTimeout, "dirty checkpoint rechecks the externally edited block", func() bool {
		progress := readProgress(t, id)
		if progress.State != "running" {
			t.Fatalf("waiting download ended prematurely: %+v", progress)
		}
		return progress.Files[0].BlocksReused == good
	})
	p.peer.startSubprocess()
	progress := finishedDownload(t, id)
	if got := progress.Files[0]; got.BlocksReused != good || got.BlocksFetched != len(data)/blocks-good {
		t.Fatalf("resume: %+v, expected %d intact blocks and %d network blocks", got, good, len(data)/blocks-good)
	}
	// The data is incompressible. Allow protocol overhead smaller than one
	// block, so rerequesting even one good block would fail this check.
	wantBytes := int64(len(data) - good*blocks)
	if wire := p.phone.bytesIn(p.peer); wire < wantBytes || wire >= wantBytes+int64(blocks) {
		t.Fatalf("resume received %d bytes for %d requested data bytes", wire, wantBytes)
	}
	assertFile(t, root, name, data)
}

type bridgeShare struct {
	peer     *node
	password string
}

func (n *node) configureBridgePeer(typ config.FolderType, shares ...bridgeShare) {
	n.t.Helper()
	var peers []*node
	for _, share := range shares {
		peers = append(peers, share.peer)
	}
	cfg := n.baseConfig(peers...)
	folder := n.folderConfig(&cfg, typ, peers...)
	for _, share := range shares {
		if share.password == "" {
			continue
		}
		dev, _, _ := cfg.Device(share.peer.id)
		dev.Untrusted = true
		cfg.SetDevice(dev)
		for i := range folder.Devices {
			if folder.Devices[i].DeviceID == dev.DeviceID {
				folder.Devices[i].EncryptionPassword = share.password
			}
		}
	}
	if n.name == "phone" {
		folder.Paused = true
	}
	n.writeConfig(cfg)
}

func TestBridgeServerPeer(t *testing.T) {
	for _, mode := range []string{"trusted", "untrusted"} {
		t.Run(mode, func(t *testing.T) {
			serverType, password := config.FolderTypeReceiveOnly, ""
			if mode == "untrusted" {
				serverType, password = config.FolderTypeReceiveEncrypted, "test-folder-password"
			}
			computer, server, phone := newNode(t, "computer"), newNode(t, "server"), newNode(t, "phone")
			files := map[string][]byte{"film/a.mkv": randomData(21, 12<<20), "film/b.srt": randomData(22, 3000)}
			for name, data := range files {
				computer.writeFile(name, data)
			}
			computer.configureBridgePeer(config.FolderTypeSendReceive, bridgeShare{server, password}, bridgeShare{phone, ""})
			server.configureBridgePeer(serverType, bridgeShare{computer, ""}, bridgeShare{phone, ""})
			phone.configureBridgePeer(config.FolderTypeReceiveOnly, bridgeShare{computer, ""}, bridgeShare{server, password})

			computer.startSubprocess()
			computer.scan()
			server.startSubprocess()
			waitFor(t, waitTimeout, "server has the computer's files", func() bool {
				c := computer.completionOf(server)
				return c.Completion == 100 && c.NeedItems == 0 && c.RemoteState == "valid"
			})
			computer.stop()
			phone.startBridge()
			phone.setIgnoreAll()
			phone.patchFolder(map[string]any{"paused": false})
			waitFor(t, waitTimeout, "phone has both files from the server", func() bool {
				for name := range files {
					if _, err := bridge.FileInfo(folderID, name); err != nil {
						return false
					}
				}
				return phone.connectedTo(server)
			})
			if phone.connectedTo(computer) {
				t.Fatal("phone is connected to the computer")
			}
			root := phone.downloadTempDir()
			finishedDownload(t, startDownload(t, root, "film/a.mkv", "film/b.srt"))
			for name, data := range files {
				assertFile(t, root, name, data)
			}
			assertOnlyIgnore(t, phone)
		})
	}
}

// TestBridgePasswordFolderAddedWhileConnected: Syncthing gives a new folder
// password only to a computer's first connection and downloads through the
// others, so the app starts a new session after it adds one
// (RestSyncEngine.restartWhenIdle). A Syncthing that updates every connection
// makes the first download work: then that restart can go.
func TestBridgePasswordFolderAddedWhileConnected(t *testing.T) {
	const password = "test-folder-password"
	const name = "Secret plan.txt"
	computer, server, phone := newNode(t, "computer"), newNode(t, "server"), newNode(t, "phone")
	data := randomData(21, 100000)
	computer.writeFile(name, data)
	computer.configureBridgePeer(config.FolderTypeSendReceive, bridgeShare{server, password})
	server.configureBridgePeer(config.FolderTypeReceiveEncrypted, bridgeShare{computer, ""}, bridgeShare{phone, ""})
	cfg := phone.baseConfig(server)
	d, _, _ := cfg.Device(server.id)
	d.Untrusted = true
	cfg.SetDevice(d)
	phone.writeConfig(cfg)
	computer.startSubprocess()
	computer.scan()
	server.startSubprocess()
	waitFor(t, waitTimeout, "server has the file", func() bool {
		c := computer.completionOf(server)
		return c.Completion == 100 && c.NeedItems == 0 && c.RemoteState == "valid"
	})
	phone.startBridge()
	waitFor(t, waitTimeout, "all connections", func() bool {
		var v struct {
			Connections map[string]struct {
				Secondary []struct{ StartedAt string }
			}
		}
		phone.get("/rest/system/connections", &v)
		secondary := v.Connections[server.id.String()].Secondary
		return len(secondary) == 2 && secondary[0].StartedAt[0] != '0' && secondary[1].StartedAt[0] != '0'
	})
	if err := phone.do("PUT", "/rest/config/folders/"+folderID, map[string]any{"id": folderID, "path": phone.dir, "type": "receiveonly", "paused": true, "fsWatcherEnabled": false,
		"devices": []map[string]any{{"deviceID": server.id.String(), "encryptionPassword": password}}}, nil); err != nil {
		t.Fatal(err)
	}
	phone.setIgnoreAll()
	phone.patchFolder(map[string]any{"paused": false})
	waitFor(t, waitTimeout, "listed", func() bool { _, err := bridge.FileInfo(folderID, name); return err == nil })
	id := startDownload(t, phone.downloadTempDir(), name)
	waitFor(t, waitTimeout, "the download over connections without the password ends", func() bool {
		return readProgress(t, id).State != "running"
	})
	if p := readProgress(t, id); p.Reason != "peers-failed" {
		t.Fatalf("download over connections without the password: %+v", p)
	}

	phone.stop()
	phone.startBridge()
	waitFor(t, waitTimeout, "the server connects again", func() bool { return phone.connectedTo(server) })
	root := phone.downloadTempDir()
	finishedDownload(t, startDownload(t, root, name))
	assertFile(t, root, name, data)
}

// Syncthing's texts for a folder password that does not fit, as the phone's
// Failure events carry them. The app recognises exactly these
// (app/src/main/java/app/avoska/engine/EncryptionWatch.kt); a Syncthing
// update that changes them fails here.
const (
	failureWrongPassword    = "different encryption passwords used"
	failurePasswordRequired = "remote expects to exchange encrypted data, but is configured for plain data"
)

// TestBridgeServerPeerPassword: the phone gives an untrusted server a wrong
// password, or none. Syncthing reports it once as a Failure event and sends
// no cluster config confirmation; the fix through the app's request (the
// folder's device list with the password, the device's trust unchanged) lets
// the download through.
func TestBridgeServerPeerPassword(t *testing.T) {
	const password = "test-folder-password"
	for _, tc := range []struct {
		name, phonePassword, failure string
	}{
		{"wrong", "not-the-password", failureWrongPassword},
		{"missing", "", failurePasswordRequired},
	} {
		t.Run(tc.name, func(t *testing.T) {
			computer, server, phone := newNode(t, "computer"), newNode(t, "server"), newNode(t, "phone")
			files := map[string][]byte{"film/a.mkv": randomData(31, 2<<20)}
			for name, data := range files {
				computer.writeFile(name, data)
			}
			computer.configureBridgePeer(config.FolderTypeSendReceive, bridgeShare{server, password}, bridgeShare{phone, ""})
			server.configureBridgePeer(config.FolderTypeReceiveEncrypted, bridgeShare{computer, ""}, bridgeShare{phone, ""})
			phone.configureBridgePeer(config.FolderTypeReceiveOnly, bridgeShare{computer, ""}, bridgeShare{server, tc.phonePassword})

			computer.startSubprocess()
			computer.scan()
			server.startSubprocess()
			waitFor(t, waitTimeout, "server has the computer's files", func() bool {
				c := computer.completionOf(server)
				return c.Completion == 100 && c.NeedItems == 0 && c.RemoteState == "valid"
			})
			computer.stop()
			phone.startBridge()
			phone.setIgnoreAll()
			phone.patchFolder(map[string]any{"paused": false})

			// The default subscription, as the app reads it: buffered from the start.
			since, failures, confirmed := 0, 0, false
			collect := func() {
				for _, ev := range phone.events(since, time.Second) {
					since = ev.ID
					switch ev.Type {
					case "Failure":
						var text string
						if json.Unmarshal(ev.Data, &text) == nil && text == tc.failure {
							failures++
						}
					case "ClusterConfigReceived":
						var data struct{ Device string }
						if json.Unmarshal(ev.Data, &data) == nil && data.Device == server.id.String() {
							confirmed = true
						}
					}
				}
			}
			waitFor(t, waitTimeout, "Failure "+strconv.Quote(tc.failure), func() bool {
				collect()
				return failures > 0
			})
			if confirmed {
				t.Fatal("the server's cluster config was confirmed despite the password failure")
			}
			if _, err := bridge.FileInfo(folderID, "film/a.mkv"); err == nil {
				t.Fatal("the phone has the server's index despite the password failure")
			}

			// The app's fix: the folder's device list with the password, in one write.
			var folder struct {
				Devices []map[string]any `json:"devices"`
			}
			phone.get("/rest/config/folders/"+folderID, &folder)
			for _, dev := range folder.Devices {
				if dev["deviceID"] == server.id.String() {
					dev["encryptionPassword"] = password
				}
			}
			if err := phone.do("PATCH", "/rest/config/folders/"+folderID, map[string]any{"devices": folder.Devices}, nil); err != nil {
				t.Fatal(err)
			}
			waitFor(t, waitTimeout, "the server's cluster config is confirmed", func() bool {
				collect()
				if !confirmed {
					return false
				}
				_, err := bridge.FileInfo(folderID, "film/a.mkv")
				return err == nil
			})
			root := phone.downloadTempDir()
			finishedDownload(t, startDownload(t, root, "film/a.mkv"))
			for name, data := range files {
				assertFile(t, root, name, data)
			}
		})
	}
}
