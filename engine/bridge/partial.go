//go:build noassets

package bridge

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"syscall"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
	"golang.org/x/sys/unix"
)

const bitmapSuffix = ".bitmap"

// The staging tree is a sibling of the output tree. Its names cannot collide
// with any indexed path published under the output root.
func stagingDir(target string) string {
	key := sha256.Sum256([]byte(target))
	return filepath.Join(filepath.Dir(target), ".avoska-parts-"+hex.EncodeToString(key[:]))
}

func stagingNames(folder, name string) (part, bitmap string) {
	key := sha256.Sum256([]byte(folder + "\x00" + name))
	base := hex.EncodeToString(key[:])
	return base + ".part", base + bitmapSuffix
}

func openStaging(target *os.Root) (*os.Root, error) {
	dir := stagingDir(target.Name())
	parent, err := os.OpenRoot(filepath.Dir(dir))
	if err != nil {
		return nil, err
	}
	defer parent.Close()
	base := filepath.Base(dir)
	if err := mkdirParents(parent, base, syncDirectory); err != nil {
		return nil, err
	}
	return parent.OpenRoot(base)
}

// StagedBytes returns the allocated bytes in the target's staging directory
// as a decimal string. A target with no staging directory has zero bytes.
func StagedBytes(targetDir string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return "", errStopped
	}
	resolved, err := instance.resolveDownloadTarget(targetDir)
	if err != nil {
		return "", err
	}
	stage, err := os.OpenFile(stagingDir(resolved), os.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW, 0)
	if errors.Is(err, fs.ErrNotExist) {
		return "0", nil
	}
	if err != nil {
		return "", err
	}
	defer stage.Close()
	files, err := stage.Readdir(-1)
	if err != nil {
		return "", err
	}
	var bytes int64
	for _, file := range files {
		if file.Mode().IsRegular() {
			bytes += int64(file.Sys().(*syscall.Stat_t).Blocks) * 512
		}
	}
	return strconv.FormatInt(bytes, 10), nil
}

type partStamp struct {
	Device uint64
	Inode  uint64
	Size   int64
	MTime  int64
	CTime  int64
}

func stamp(file *os.File) (partStamp, error) {
	var st unix.Stat_t
	if err := unix.Fstat(int(file.Fd()), &st); err != nil {
		return partStamp{}, err
	}
	if st.Mode&unix.S_IFMT != unix.S_IFREG || st.Nlink != 1 {
		return partStamp{}, errors.New("partial file must be a regular file with one link")
	}
	return partStamp{uint64(st.Dev), uint64(st.Ino), st.Size, st.Mtim.Nano(), st.Ctim.Nano()}, nil
}

type verifiedBlocks struct {
	// Folder and Name identify the indexed file, since staged names are hashes.
	Folder     string `json:",omitempty"`
	Name       string `json:",omitempty"`
	BlocksHash []byte
	Stamp      partStamp
	Bits       []byte
	Pending    []int `json:",omitempty"`
	Checksum   [sha256.Size]byte
}

type partialFile struct {
	root   *os.Root
	folder string
	file   *os.File
	part   string
	bitmap string
	state  verifiedBlocks
}

func openPartial(ctx context.Context, stage *os.Root, folder string, fi protocol.FileInfo) (*partialFile, error) {
	part, bitmap := stagingNames(folder, fi.Name)
	p := &partialFile{root: stage, folder: folder, part: part, bitmap: bitmap}
	f, err := stage.OpenFile(part, os.O_CREATE|os.O_RDWR|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0o600)
	if err != nil {
		return nil, err
	}
	p.file = f
	if err := p.load(ctx, fi, f); err != nil {
		f.Close()
		return nil, err
	}
	return p, nil
}

// Sync every target ancestor below the durable app base, including entries
// left by an interrupted attempt.
func mkdirDownloadRoot(base, target string, syncParent func(*os.Root, string) error) error {
	relative, err := relativeDownloadTarget(base, target)
	if err != nil {
		return err
	}
	root, err := os.OpenRoot(base)
	if err != nil {
		return err
	}
	defer root.Close()
	return mkdirParents(root, relative, syncParent)
}

func relativeDownloadTarget(base, target string) (string, error) {
	relative, err := filepath.Rel(base, target)
	if err != nil || relative == "." || !filepath.IsLocal(relative) {
		return "", errors.New("download target must be inside the app-private directory containing the engine home")
	}
	return relative, nil
}

func mkdirParents(root *os.Root, dir string, syncParent func(*os.Root, string) error) error {
	if dir == "." {
		return nil
	}
	parent := filepath.Dir(dir)
	if err := mkdirParents(root, parent, syncParent); err != nil {
		return err
	}
	if err := root.Mkdir(dir, 0o700); err != nil && !errors.Is(err, fs.ErrExist) {
		return err
	}
	info, err := root.Lstat(dir)
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return errors.New("download directory is not a real directory")
	}
	// An existing directory may have just been created by another file's
	// worker. Make its entry durable before depending on it either way.
	return syncParent(root, parent)
}

func (p *partialFile) load(ctx context.Context, fi protocol.FileInfo, reader io.ReaderAt) error {
	existing, err := stamp(p.file)
	if err != nil {
		return err
	}
	bitmapBytes := (len(fi.Blocks) + 7) / 8
	raw, err := p.readBitmap(bitmapBytes)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	var saved verifiedBlocks
	var check func(int) bool
	if json.Unmarshal(raw, &saved) == nil &&
		bytes.Equal(saved.BlocksHash, fi.BlocksHash) &&
		len(saved.Bits) == bitmapBytes && saved.Checksum == saved.checksum() {
		if saved.Stamp == existing {
			p.state = saved
			if len(saved.Pending) == 0 {
				if saved.Folder == p.folder && saved.Name == fi.Name {
					return nil
				}
				// A bitmap from an older bridge gains the file's identity.
				p.state.Folder, p.state.Name = p.folder, fi.Name
				return p.saveBitmap()
			}
			// The journal was committed before any write changed the part.
			return p.checkpoint()
		}
		if saved.matchesPendingWrite(existing, fi.Blocks) {
			p.state = saved
			check = func(i int) bool { return slices.Contains(saved.Pending, i) }
		}
	}

	// While the bridge owns the staged file, the journal accounts for the
	// only writes that can change its stamp. Other stamp or identity changes
	// require checking the existing bytes against the index.
	if check == nil {
		p.state = verifiedBlocks{BlocksHash: fi.BlocksHash, Bits: make([]byte, bitmapBytes)}
	}
	p.state.Folder, p.state.Name = p.folder, fi.Name
	if err := verifyOnDisk(ctx, reader, fi, existing.Size, check, p.mark); err != nil {
		return err
	}
	return p.checkpoint()
}

func (s verifiedBlocks) matchesPendingWrite(current partStamp, blocks []protocol.BlockInfo) bool {
	if len(s.Pending) == 0 || current.Device != s.Stamp.Device ||
		current.Inode != s.Stamp.Inode || current.Size < s.Stamp.Size {
		return false
	}
	maxSize := s.Stamp.Size
	for _, i := range s.Pending {
		if i < 0 || i >= len(blocks) || s.Bits[i/8]&(1<<uint(i%8)) != 0 {
			return false
		}
		maxSize = max(maxSize, blocks[i].Offset+int64(blocks[i].Size))
	}
	return current.Size <= maxSize
}

func (s verifiedBlocks) checksum() [sha256.Size]byte {
	h := sha256.New()
	h.Write(s.Bits)
	var index [8]byte
	for _, i := range s.Pending {
		binary.LittleEndian.PutUint64(index[:], uint64(i))
		h.Write(index[:])
	}
	var checksum [sha256.Size]byte
	h.Sum(checksum[:0])
	return checksum
}

// A crash can happen after publication, or after earlier files in a job
// have finished. Check that a final file is intact before skipping requests.
func alreadyPublished(ctx context.Context, root, stage *os.Root, folder string, fi protocol.FileInfo, syncParent func(*os.Root, string) error) (bool, error) {
	dst := filepath.FromSlash(fi.Name)
	part, bitmap := stagingNames(folder, fi.Name)
	if _, err := stage.Lstat(part); !errors.Is(err, fs.ErrNotExist) {
		return false, err
	}
	f, err := root.OpenFile(dst, os.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0)
	if errors.Is(err, fs.ErrNotExist) || errors.Is(err, unix.ELOOP) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != fi.Size || !info.ModTime().Equal(fi.ModTime()) {
		return false, err
	}
	matching := 0
	if err := verifyOnDisk(ctx, f, fi, info.Size(), nil, func(int) { matching++ }); err != nil {
		return false, err
	}
	if matching != len(fi.Blocks) {
		return false, nil
	}

	if err := finishPublication(stage, bitmap,
		func() error { return syncParent(root, filepath.Dir(dst)) },
		func() error { return syncParent(stage, ".") },
	); err != nil {
		return false, err
	}
	return true, nil
}

func verifyOnDisk(ctx context.Context, reader io.ReaderAt, fi protocol.FileInfo, size int64, check func(int) bool, matched func(int)) error {
	var buf []byte
	for i, block := range fi.Blocks {
		if err := ctx.Err(); err != nil {
			return err
		}
		if block.Offset+int64(block.Size) > size {
			break
		}
		if check != nil && !check(i) {
			continue
		}
		if cap(buf) < block.Size {
			buf = make([]byte, block.Size)
		}
		data := buf[:block.Size]
		if _, err := reader.ReadAt(data, block.Offset); err != nil {
			return err
		}
		if hashMatches(data, block.Hash) {
			matched(i)
		}
	}
	return nil
}

func (p *partialFile) readBitmap(bitmapBytes int) ([]byte, error) {
	f, err := p.root.OpenFile(p.bitmap, os.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	if _, err := stamp(f); err != nil {
		return nil, err
	}
	// The encoding adds base64 and a fixed-size header.
	return io.ReadAll(io.LimitReader(f, 2*int64(bitmapBytes)+1024+20*flushBatch))
}

func (p *partialFile) verified(i int) bool {
	return p.state.Bits[i/8]&(1<<uint(i%8)) != 0
}

func (p *partialFile) mark(i int) {
	p.state.Bits[i/8] |= 1 << uint(i%8)
}

func (p *partialFile) beginBatch(batch []int) error {
	p.state.Pending = batch
	return p.saveBitmap()
}

func (p *partialFile) checkpoint() error {
	if err := p.file.Sync(); err != nil {
		return err
	}
	st, err := stamp(p.file)
	if err != nil {
		return err
	}
	p.state.Stamp = st
	p.state.Pending = nil
	return p.saveBitmap()
}

func (p *partialFile) saveBitmap() error {
	p.state.Checksum = p.state.checksum()

	tmp := p.bitmap + ".tmp"
	if err := p.root.Remove(tmp); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	f, err := p.root.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	defer p.root.Remove(tmp)
	err = json.NewEncoder(f).Encode(p.state)
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	if err := p.root.Rename(tmp, p.bitmap); err != nil {
		return err
	}
	return syncDirectory(p.root, ".")
}

func (p *partialFile) publish(output *os.Root, dst string, size int64, mtime time.Time) error {
	if err := p.file.Truncate(size); err != nil {
		return err
	}
	if err := p.root.Chtimes(p.part, mtime, mtime); err != nil {
		return err
	}
	if err := p.file.Sync(); err != nil {
		return err
	}
	if err := p.file.Close(); err != nil {
		return err
	}
	from, err := p.root.Open(".")
	if err != nil {
		return err
	}
	defer from.Close()
	to, err := output.Open(filepath.Dir(dst))
	if err != nil {
		return err
	}
	defer to.Close()
	if err := unix.Renameat(int(from.Fd()), p.part, int(to.Fd()), filepath.Base(dst)); err != nil {
		return err
	}
	return finishPublication(p.root, p.bitmap, to.Sync, from.Sync)
}

func finishPublication(stage *os.Root, bitmap string, syncDestination, syncStaging func() error) error {
	if err := syncDestination(); err != nil {
		return err
	}
	if err := stage.Remove(bitmap); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return syncStaging()
}

func syncDirectory(root *os.Root, name string) error {
	dir, err := root.Open(name)
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}
