//go:build noassets

package engine

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
)

// TestDatabaseMaintenance measures how the phone's index database grows while a
// computer changes files, with and without Syncthing's maintenance after each
// round, which the bridge does not start. ENGINE_DATABASE_DIR keeps the
// database without maintenance for TestMaintenanceInterrupted.
func TestDatabaseMaintenance(t *testing.T) {
	files := envInt("ENGINE_DATABASE_FILES", 0)
	if files == 0 {
		t.Skip("set ENGINE_DATABASE_FILES to the number of files to run the database measurement")
	}
	const perDir, size, rounds = 100, 3 << 20, 5
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	name := func(i, version int) string {
		return fmt.Sprintf("Photos/2024/Camera roll %04d/IMG_%06d version %d.jpg", i/perDir, i, version)
	}
	// Sparse: 24 blocks in the index for each file, one page on disk.
	write := func(i, content int) {
		path := p.peer.path(name(i, 0))
		if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, fmt.Appendf(nil, "%d %d", i, content), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.Truncate(path, size); err != nil {
			t.Fatal(err)
		}
	}
	for i := range files {
		write(i, 0)
	}
	pc := p.peer.baseConfig(p.phone)
	p.peer.folderConfig(&pc, config.FolderTypeSendReceive, p.phone)
	p.peer.writeConfig(pc)
	fc := p.phone.baseConfig(p.peer)
	ff := p.phone.folderConfig(&fc, config.FolderTypeReceiveOnly, p.peer)
	ff.Paused = true
	ff.IgnorePerms = true
	p.phone.writeConfig(fc)
	p.peer.startSubprocess()

	database := filepath.Join(p.phone.home, "index-v2")
	scan := func() {
		if err := p.peer.doTimeout(60*time.Minute, "POST", "/rest/db/scan?folder="+folderID, nil, nil); err != nil {
			t.Fatal(err)
		}
	}
	session := func(first bool) string {
		want := p.peer.status().Sequence
		p.phone.startBridge()
		if first {
			p.phone.setIgnoreAll()
			p.phone.patchFolder(map[string]any{"paused": false})
		}
		var log int64
		idle := time.Now()
		waitFor(t, 60*time.Minute, "the peer's index", func() bool {
			log = max(log, walSize(database))
			var received completion
			err := p.phone.do("GET", "/rest/db/completion?folder="+folderID+"&device="+p.peer.id.String(), nil, &received)
			var state folderStatus
			if err != nil || received.Sequence < want || received.RemoteState != "valid" ||
				p.phone.do("GET", "/rest/db/status?folder="+folderID, nil, &state) != nil || state.State != "idle" {
				idle = time.Now()
			}
			// Syncthing records what it ignores after the index is complete.
			return time.Since(idle) > 3*time.Second
		})
		if got, want := p.phone.status().GlobalTotalItems, p.peer.status().LocalTotalItems; got != want {
			t.Fatalf("the phone lists %d items, the computer has %d", got, want)
		}
		running := dirSize(database)
		p.phone.stop()
		return fmt.Sprintf("%.1f MiB while running (write-ahead log up to %.1f), %.1f MiB after the stop, %.1f of them free",
			mib(uint64(running)), mib(uint64(log)), mib(uint64(dirSize(database))), freeMiB(t, database))
	}

	scan()
	result(t, "%d files of %d blocks: %s", files, size/(128<<10), session(true))
	maintained := filepath.Join(p.phone.home, "maintained")
	if err := os.CopyFS(maintained, os.DirFS(database)); err != nil {
		t.Fatal(err)
	}
	swap := func() {
		other := filepath.Join(p.phone.home, "other")
		for _, move := range [][2]string{{database, other}, {maintained, database}, {other, maintained}} {
			if err := os.Rename(move[0], move[1]); err != nil {
				t.Fatal(err)
			}
		}
	}
	var last time.Duration
	for round := 1; round <= rounds; round++ {
		// Each round a tenth of the files gets new content and another tenth a new name.
		for i := range files {
			switch (i + round) % 10 {
			case 0:
				write(i, round)
			case 5:
				if err := os.Rename(p.peer.path(name(i, 0)), p.peer.path(name(i, round))); err != nil {
					t.Fatal(err)
				}
			}
		}
		scan()
		result(t, "round %d without maintenance: %s", round, session(false))
		swap()
		result(t, "round %d with maintenance: %s", round, session(false))
		m := maintain(t, p.peer.id, database, false)
		result(t, "round %d maintenance: %v, %.1f MiB free after it", round, m, freeMiB(t, database))
		last = m.took
		swap()
	}
	if keep := os.Getenv("ENGINE_DATABASE_DIR"); keep != "" {
		if err := os.CopyFS(filepath.Join(keep, "index-v2"), os.DirFS(database)); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(keep, "peer"), []byte(p.peer.id.String()), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	// A session after a kill in the middle of the maintenance gets the next changes.
	ff.Paused = false
	p.phone.writeConfig(fc)
	p.phone.apiAddr, p.phone.apiKey = fc.GUI.RawAddress, fc.GUI.APIKey
	killMaintenance(t, p.phone, last/2)
	write(0, rounds+1)
	scan()
	result(t, "session after a kill in the maintenance: %s", session(false))
}

// TestMaintenanceInterrupted measures the maintenance of the database that
// TestDatabaseMaintenance kept, on the host or on a phone: how long it takes
// and blocks reads and writes, and what a stop and a kill during it do.
func TestMaintenanceInterrupted(t *testing.T) {
	kept := os.Getenv("ENGINE_DATABASE_DIR")
	if kept == "" {
		t.Skip("set ENGINE_DATABASE_DIR to the directory that TestDatabaseMaintenance filled")
	}
	text, err := os.ReadFile(filepath.Join(kept, "peer"))
	if err != nil {
		t.Fatal(err)
	}
	peerID, err := protocol.DeviceIDFromString(string(text))
	if err != nil {
		t.Fatal(err)
	}
	phone := newNode(t, "phone")
	peer := &node{name: "computer", id: peerID, bepAddr: freeAddr(t)}
	cfg := phone.baseConfig(peer)
	phone.folderConfig(&cfg, config.FolderTypeReceiveOnly, peer)
	phone.writeConfig(cfg)
	if err := os.WriteFile(filepath.Join(phone.dir, ".stignore"), []byte("*\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	database := filepath.Join(phone.home, "index-v2")
	fresh := func() {
		if err := os.RemoveAll(database); err != nil {
			t.Fatal(err)
		}
		if err := os.CopyFS(database, os.DirFS(kept+"/index-v2")); err != nil {
			t.Fatal(err)
		}
		syscall.Sync()
		// Only root can; the first reads then come from the disk, as on a phone.
		_ = os.WriteFile("/proc/sys/vm/drop_caches", []byte("3"), 0)
	}
	session := func() (time.Duration, int) {
		took := phone.startInProcess()
		var s folderStatus
		waitFor(t, 5*time.Minute, "the folder", func() bool {
			return phone.do("GET", "/rest/db/status?folder="+folderID, nil, &s) == nil && s.State == "idle"
		})
		return took, s.GlobalTotalItems
	}

	fresh()
	started, items := session()
	result(t, "%d items: start %v, stop without maintenance %v", items, started, phone.stop())
	fresh()
	whole := maintain(t, peerID, database, false)
	result(t, "maintenance alone: %v", whole)
	fresh()
	result(t, "maintenance during reads and writes: %v", maintain(t, peerID, database, true))

	check := func(what string) {
		if _, err := bridge.CheckDatabase(phone.home); err != nil {
			t.Fatalf("%s: %v", what, err)
		}
		_, got := session()
		if got != items {
			t.Fatalf("%s: %d items, want %d", what, got, items)
		}
		result(t, "%s; database intact, next session as before, stop %v", what, phone.stop())
	}
	for _, percent := range []int{10, 30, 50, 70, 90} {
		at := whole.took * time.Duration(percent) / 100
		fresh() // a maintenance that finished finds nothing more to do
		session()
		done := phone.emb.app.StartMaintenance()
		time.Sleep(at)
		stopped := phone.stop()
		state := "no answer"
		select {
		case err := <-done:
			state = fmt.Sprint(err)
		default:
		}
		check(fmt.Sprintf("stop at %v: took %v, maintenance: %s", at, stopped, state))
	}
	for _, percent := range []int{10, 30, 50, 70, 90} {
		at := whole.took * time.Duration(percent) / 100
		fresh()
		log := killMaintenance(t, phone, at)
		check(fmt.Sprintf("kill at %v: write-ahead log left %.1f MiB", at, mib(uint64(log))))
		result(t, "%.1f MiB free, then maintenance: %v", freeMiB(t, database), maintain(t, peerID, database, false))
	}
}

// killMaintenance starts Syncthing in a process of its own, kills it `after`
// the start of its maintenance and returns the size of the write-ahead logs.
func killMaintenance(t *testing.T, phone *node, after time.Duration) int64 {
	t.Helper()
	t.Setenv(helperMaintainEnv, "1")
	started := filepath.Join(phone.home, "maintenance-started")
	phone.startSubprocess()
	waitFor(t, waitTimeout, "the maintenance", func() bool { _, err := os.Stat(started); return err == nil })
	time.Sleep(after)
	phone.kill()
	if err := os.Remove(started); err != nil {
		t.Fatal(err)
	}
	if err := os.Unsetenv(helperMaintainEnv); err != nil {
		t.Fatal(err)
	}
	return walSize(filepath.Join(phone.home, "index-v2"))
}

// maintenance is what one maintenance took.
type maintenance struct {
	took         time.Duration
	log          int64  // the most its write-ahead logs held
	before, peak uint64 // memory of the process
	calls        string // reads and writes meanwhile
}

func (m maintenance) String() string {
	return fmt.Sprintf("%v, write-ahead log up to %.1f MiB, memory %.0f to %.0f MiB%s",
		m.took.Round(time.Millisecond), mib(uint64(m.log)), mib(m.before), mib(m.peak), m.calls)
}

// maintain runs Syncthing's maintenance on a database no Syncthing uses; busy
// also reads and writes it all the time, before and during the maintenance.
func maintain(t *testing.T, peer protocol.DeviceID, path string, busy bool) maintenance {
	t.Helper()
	sdb, err := syncthing.OpenDatabase(path, deleteRetention)
	if err != nil {
		t.Fatal(err)
	}
	defer sdb.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	service := sdb.Service(0)
	go func() { _ = service.Serve(ctx) }()

	var during atomic.Bool
	var workers sync.WaitGroup
	calls := make([]string, 3)
	work := func(n int, name string, pause time.Duration, call func(i int) error) {
		workers.Add(1)
		go func() {
			defer workers.Done()
			var took [2][]time.Duration
			for i := 0; ctx.Err() == nil; i++ {
				start, in := time.Now(), during.Load()
				if err := call(i); err != nil {
					t.Errorf("%s: %v", name, err)
					return
				}
				// A call counts as during the maintenance when either end of it was.
				k := 0
				if in || during.Load() {
					k = 1
				}
				took[k] = append(took[k], time.Since(start))
				time.Sleep(pause)
			}
			calls[n] = fmt.Sprintf("; %s before: %s, during: %s", name, stats(took[0]), stats(took[1]))
		}()
	}
	if busy {
		var names []string
		files, _ := sdb.AllGlobalFiles(folderID)
		for f := range files {
			if names = append(names, f.Name); len(names) == 1000 {
				break
			}
		}
		sequence, err := sdb.GetDeviceSequence(folderID, peer)
		if err != nil {
			t.Fatal(err)
		}
		work(0, "read of one file", 5*time.Millisecond, func(i int) error {
			_, _, err := sdb.GetGlobalFile(folderID, names[i%len(names)])
			return err
		})
		work(1, "write of one file", 5*time.Millisecond, func(i int) error {
			sequence++
			f := protocol.FileInfo{Name: fmt.Sprintf("written/%d", i%100), Sequence: sequence, Size: 1, ModifiedS: int64(i),
				Version: protocol.Vector{}.Update(peer.Short()), Blocks: []protocol.BlockInfo{{Size: 1, Hash: make([]byte, 32)}}}
			return sdb.Update(folderID, peer, []protocol.FileInfo{f})
		})
		work(2, "read of the list", 100*time.Millisecond, func(int) error {
			files, failed := sdb.AllGlobalFiles(folderID)
			for range files { //nolint:revive // reads them all
			}
			return failed()
		})
	}
	// StartMaintenance does nothing until Serve listens.
	time.Sleep(time.Second)
	if busy {
		time.Sleep(10 * time.Second)
	}
	m := maintenance{before: anonymousMemory()}
	start := time.Now()
	during.Store(true)
	done := service.StartMaintenance()
	for waiting := true; waiting; {
		select {
		case err = <-done:
			waiting = false
		case <-time.After(5 * time.Millisecond):
			m.log, m.peak = max(m.log, walSize(path)), max(m.peak, anonymousMemory())
		}
	}
	m.took = time.Since(start)
	during.Store(false)
	cancel()
	workers.Wait()
	m.calls = strings.Join(calls, "")
	if err != nil {
		t.Fatal(err)
	}
	return m
}

// walSize is the size of the write-ahead logs in a database directory.
func walSize(dir string) (total int64) {
	names, _ := filepath.Glob(filepath.Join(dir, "*-wal"))
	for _, name := range names {
		if fi, err := os.Stat(name); err == nil {
			total += fi.Size()
		}
	}
	return total
}

// freeMiB is the space inside the files of a stopped database that new rows fill first.
func freeMiB(t *testing.T, dir string) float64 {
	t.Helper()
	names, _ := filepath.Glob(filepath.Join(dir, "*.db"))
	var total float64
	for _, name := range names {
		db, err := sql.Open(sql.Drivers()[0], "file:"+name)
		if err != nil {
			t.Fatal(err)
		}
		var pages, size float64
		err = errors.Join(db.QueryRow("PRAGMA freelist_count").Scan(&pages), db.QueryRow("PRAGMA page_size").Scan(&size), db.Close())
		if err != nil {
			t.Fatal(err)
		}
		total += pages * size / (1 << 20)
	}
	return total
}

// anonymousMemory is this process's memory that no file backs.
func anonymousMemory() uint64 {
	status, _ := os.ReadFile("/proc/self/status")
	_, rest, _ := strings.Cut(string(status), "RssAnon:")
	var kib uint64
	_, _ = fmt.Sscan(rest, &kib)
	return kib << 10
}
