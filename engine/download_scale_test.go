//go:build noassets

package engine

import (
	"encoding/binary"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
)

// writeSparseUnique creates a sparse file of size bytes with 16 distinct
// bytes at the start of every 128 KiB, so every block hash and every block
// list is unique (Syncthing deduplicates block lists, and its index
// compression would shrink repeated hashes) while the file allocates only
// one page per block.
func writeSparseUnique(t *testing.T, path string, seed uint64, size int64) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if err := f.Truncate(size); err != nil {
		t.Fatal(err)
	}
	var mark [16]byte
	for off := int64(0); off < size; off += 128 << 10 {
		binary.LittleEndian.PutUint64(mark[:], seed)
		binary.LittleEndian.PutUint64(mark[8:], uint64(off))
		if _, err := f.WriteAt(mark[:], off); err != nil {
			t.Fatal(err)
		}
	}
}

func cpuTime() time.Duration {
	var ru syscall.Rusage
	_ = syscall.Getrusage(syscall.RUSAGE_SELF, &ru)
	return time.Duration(ru.Utime.Nano() + ru.Stime.Nano())
}

type refresh struct {
	connected, index time.Duration // from the start
	wall, cpu        time.Duration // start to exchange over
	in, out          int64
	dbBytes          int64
}

func (r refresh) String() string {
	return fmt.Sprintf("connected after %v, index received after %v, exchange over after %v, CPU %v, received %.1f KiB, sent %.1f KiB, phone database %.1f MiB",
		r.connected.Round(time.Millisecond), r.index.Round(time.Millisecond), r.wall.Round(time.Millisecond), r.cpu.Round(time.Millisecond), float64(r.in)/1024, float64(r.out)/1024, mib(uint64(r.dbBytes)))
}

func (n *node) bytesOut(d *node) int64 {
	n.t.Helper()
	var resp struct {
		Connections map[string]struct {
			OutBytesTotal int64 `json:"outBytesTotal"`
		} `json:"connections"`
	}
	n.get("/rest/system/connections", &resp)
	return resp.Connections[d.id.String()].OutBytesTotal
}

// settleBytes waits until the byte counters of the phone's connection stop
// moving for quiet, so they cover the whole exchange.
func settleBytes(p *pair, quiet time.Duration) (in, out int64) {
	last, since := int64(-1), time.Now()
	for {
		in, out = p.phone.bytesIn(p.peer), p.phone.bytesOut(p.peer)
		if in+out != last {
			last, since = in+out, time.Now()
		} else if time.Since(since) >= quiet {
			return in, out
		}
		time.Sleep(100 * time.Millisecond)
	}
}

// TestBridgeIndexScale measures cold, warm and delta index refreshes
// over a synthetic 20 GB library with about 10,000 files.
func TestBridgeIndexScale(t *testing.T) {
	if os.Getenv("ENGINE_INDEX_SCALE") != "1" {
		t.Skip("set ENGINE_INDEX_SCALE=1 to run the large index test")
	}
	nBig := envInt("ENGINE_INDEX_SCALE_BIG", 200)      // 100 MiB each
	nSmall := envInt("ENGINE_INDEX_SCALE_SMALL", 9800) // 1 KiB each
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	t0 := time.Now()
	for i := 0; i < nBig; i++ {
		writeSparseUnique(t, p.peer.path(fmt.Sprintf("videos/s%02d/v%04d.mkv", i/20, i)), uint64(i), 100<<20)
	}
	for i := 0; i < nSmall; i++ {
		p.peer.writeFile(fmt.Sprintf("docs/d%03d/f%05d.txt", i/100, i), randomData(uint64(i), 1024))
	}
	gen := time.Since(t0)

	pc := p.peer.baseConfig(p.phone)
	p.peer.folderConfig(&pc, config.FolderTypeSendReceive, p.phone)
	p.peer.writeConfig(pc)
	fc := p.phone.baseConfig(p.peer)
	ff := p.phone.folderConfig(&fc, config.FolderTypeReceiveOnly, p.peer)
	ff.Paused = true
	ff.IgnorePerms = true
	ff.MaxConflicts = 0
	p.phone.writeConfig(fc)
	p.peer.startSubprocess()
	t0 = time.Now()
	p.peer.scan()
	st := p.peer.status()
	result(t, "library: %d files of 100 MiB + %d of 1 KiB = %.1f GiB, %d items; generated in %v, computer scan %v",
		nBig, nSmall, float64(int64(nBig)*100<<20+int64(nSmall)<<10)/(1<<30), st.LocalTotalItems, gen.Round(time.Millisecond), time.Since(t0).Round(time.Millisecond))

	dbSize := func() int64 { return dirSize(filepath.Join(p.phone.home, "index-v2")) }
	// measure runs one phone session from start until the index exchange is
	// over in both directions and the byte counters are quiet.
	measure := func(first bool, wantSeq int64) refresh {
		cpu0, t0 := cpuTime(), time.Now()
		p.phone.startBridge()
		if first {
			p.phone.setIgnoreAll()
			p.phone.patchFolder(map[string]any{"paused": false})
		}
		var r refresh
		waitFor(t, waitTimeout, "connected", func() bool { return p.phone.connectedTo(p.peer) })
		r.connected = time.Since(t0)
		waitFor(t, 4*waitTimeout, "up to the peer's index sequence", func() bool {
			var received completion
			err := p.phone.do("GET", "/rest/db/completion?folder="+folderID+"&device="+p.peer.id.String(), nil, &received)
			return err == nil && received.Sequence >= wantSeq && received.RemoteState == "valid"
		})
		r.index = time.Since(t0)
		waitFor(t, 10*waitTimeout, "phone synced under \"*\"", p.phone.synced)
		waitPeerIndex(t, p, "computer has the phone's latest index", nil)
		r.wall, r.cpu = time.Since(t0), cpuTime()-cpu0
		r.in, r.out = settleBytes(p, 2*time.Second)
		p.phone.stop()
		r.dbBytes = dbSize()
		return r
	}

	cold := measure(true, st.Sequence)
	result(t, "cold first index: %v", cold)
	result(t, "computer local sequence: %d after its scan, %d after the cold session", st.Sequence, p.peer.status().Sequence)
	warm := measure(false, st.Sequence)
	result(t, "warm reconnect, no change: %v", warm)

	// Small delta while the phone is off: 20 files changed, 5 added, one
	// big file appended to.
	for i := 0; i < 20; i++ {
		p.peer.writeFile(fmt.Sprintf("docs/d%03d/f%05d.txt", i, i*100), randomData(uint64(90000+i), 2048))
	}
	for i := 0; i < 5; i++ {
		p.peer.writeFile(fmt.Sprintf("docs/new/n%d.txt", i), randomData(uint64(95000+i), 512))
	}
	f, err := os.OpenFile(p.peer.path("videos/s00/v0000.mkv"), os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	_, err = f.Write(randomData(99, 4096))
	closeErr := f.Close()
	if err != nil || closeErr != nil {
		t.Fatalf("append delta: %v, close: %v", err, closeErr)
	}
	p.peer.scan()
	st2 := p.peer.status()
	delta := measure(false, st2.Sequence)
	result(t, "warm reconnect, 20 files changed, 5 added, one 100 MiB file appended to: %v", delta)
}

func dirSize(dir string) int64 {
	var total int64
	_ = filepath.WalkDir(dir, func(_ string, d fs.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			if fi, err := d.Info(); err == nil {
				total += fi.Size()
			}
		}
		return nil
	})
	return total
}
