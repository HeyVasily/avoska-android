//go:build noassets

package engine

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/syncthing"
)

// TestDatabaseMaintenance measures how the phone's index database grows while a
// computer changes files, and what Syncthing's maintenance, which the bridge
// does not start, gives back and costs.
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
		if err := p.peer.doTimeout(20*time.Minute, "POST", "/rest/db/scan?folder="+folderID, nil, nil); err != nil {
			t.Fatal(err)
		}
	}
	session := func(first bool) (running, stopped int64) {
		want := p.peer.status().Sequence
		p.phone.startBridge()
		if first {
			p.phone.setIgnoreAll()
			p.phone.patchFolder(map[string]any{"paused": false})
		}
		waitFor(t, 20*time.Minute, "the peer's index", func() bool {
			var received completion
			err := p.phone.do("GET", "/rest/db/completion?folder="+folderID+"&device="+p.peer.id.String(), nil, &received)
			return err == nil && received.Sequence >= want && received.RemoteState == "valid"
		})
		running = dirSize(database)
		p.phone.stop()
		return running, dirSize(database)
	}
	maintain := func(path string) (time.Duration, int64) {
		sdb, err := syncthing.OpenDatabase(path, 10920*time.Hour)
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancel(context.Background())
		service := sdb.Service(0)
		go func() { _ = service.Serve(ctx) }()
		// StartMaintenance does nothing until Serve listens.
		time.Sleep(time.Second)
		start := time.Now()
		err = <-service.StartMaintenance()
		took := time.Since(start)
		cancel()
		sdb.Close()
		if err != nil {
			t.Fatal(err)
		}
		return took, dirSize(path)
	}

	scan()
	running, stopped := session(true)
	result(t, "%d files of %d blocks: database %.1f MiB while running, %.1f MiB after the stop",
		files, size/(128<<10), mib(uint64(running)), mib(uint64(stopped)))
	fresh := filepath.Join(p.phone.home, "fresh")
	if err := os.CopyFS(fresh, os.DirFS(database)); err != nil {
		t.Fatal(err)
	}
	change := func(round int) {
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
		running, stopped = session(false)
		result(t, "after round %d (a tenth changed, a tenth renamed): %.1f MiB while running, %.1f MiB after the stop",
			round, mib(uint64(running)), mib(uint64(stopped)))
	}
	for round := 1; round < rounds; round++ {
		change(round)
	}
	took, after := maintain(database)
	result(t, "maintenance after the changes: %v, database %.1f MiB", took.Round(time.Millisecond), mib(uint64(after)))
	took, after = maintain(database)
	result(t, "maintenance again, nothing changed: %v, database %.1f MiB", took.Round(time.Millisecond), mib(uint64(after)))
	change(rounds)
	took, after = maintain(fresh)
	result(t, "maintenance right after the first index: %v, database %.1f MiB", took.Round(time.Millisecond), mib(uint64(after)))
}
