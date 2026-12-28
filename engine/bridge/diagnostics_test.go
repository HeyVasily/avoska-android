//go:build noassets

package bridge

import (
	"bytes"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/syncthing"
)

// TestCrashOutput: a panic from PanicForTest ends the process, and its trace
// is in the file SetCrashOutput named even when tracebacks start disabled.
func TestCrashOutput(t *testing.T) {
	const childPath = "ENGINE_TEST_CRASH_OUTPUT"
	if path := os.Getenv(childPath); path != "" {
		if err := SetCrashOutput(path); err != nil {
			t.Fatal(err)
		}
		PanicForTest("crash output marker")
		select {} // the panic ends the process
	}
	path := filepath.Join(t.TempDir(), "crash.txt")
	if err := os.WriteFile(path, []byte("an older crash\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	self, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(self, "-test.run=^TestCrashOutput$")
	cmd.Env = append(os.Environ(), childPath+"="+path, "GOTRACEBACK=none")
	out, err := cmd.CombinedOutput()
	var exit *exec.ExitError
	if !errors.As(err, &exit) || exit.ExitCode() != 2 {
		t.Fatalf("child did not end with exit status 2: %v\n%s", err, out)
	}
	trace, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"panic: PanicForTest: crash output marker", "goroutine ", "PanicForTest.func1"} {
		if !bytes.Contains(trace, []byte(want)) {
			t.Fatalf("crash output lacks %q:\n%s", want, trace)
		}
	}
	if bytes.Contains(trace, []byte("an older crash")) {
		t.Fatalf("crash output kept the older content:\n%s", trace)
	}
}

// TestDatabaseMaintenance: a session runs Syncthing's maintenance once the
// interval since the last one has passed, and not before.
func TestDatabaseMaintenance(t *testing.T) {
	home := t.TempDir()
	t.Cleanup(func() { _ = Stop() })
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	if err := Stop(); err != nil {
		t.Fatal(err)
	}
	due := time.Now().Add(5 * time.Second)
	last, err := due.Add(-7 * 24 * time.Hour).MarshalBinary()
	if err != nil {
		t.Fatal(err)
	}
	sdb, err := syncthing.OpenDatabase(filepath.Join(home, databaseDir), deleteRetention)
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(sdb.PutKV("dbsvc/lastMaint", last), sdb.Close()); err != nil {
		t.Fatal(err)
	}
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	for instance.app.LastMaintenanceTime().Before(due) {
		if time.Since(due) > 30*time.Second {
			t.Fatalf("no maintenance 30 s after it was due; the last one: %v", instance.app.LastMaintenanceTime())
		}
		time.Sleep(50 * time.Millisecond)
	}
}

// TestCheckDatabase: after a clean stop every database passes the integrity
// check and its write-ahead log is checkpointed; a damaged file fails it.
func TestCheckDatabase(t *testing.T) {
	home := t.TempDir()
	t.Cleanup(func() { _ = Stop() })
	if _, err := CheckDatabase(home); err == nil {
		t.Fatal("CheckDatabase passed without a database")
	}
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	if _, err := CheckDatabase(home); !errors.Is(err, ErrRunning) {
		t.Fatalf("CheckDatabase while running: %v, want ErrRunning", err)
	}
	if err := Stop(); err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(home, databaseDir)
	wals, err := filepath.Glob(filepath.Join(dir, "*-wal"))
	if err != nil {
		t.Fatal(err)
	}
	for _, wal := range wals {
		if info, err := os.Stat(wal); err == nil && info.Size() > 0 {
			t.Errorf("%s has %d bytes after a clean stop", filepath.Base(wal), info.Size())
		}
	}
	result, err := CheckDatabase(home)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(result, "main.db: ok") {
		t.Fatalf("result lacks main.db: %q", result)
	}

	main := filepath.Join(dir, "main.db")
	data, err := os.ReadFile(main)
	if err != nil {
		t.Fatal(err)
	}
	if len(data) < 3*4096 {
		t.Fatalf("main.db has only %d bytes", len(data))
	}
	copy(data[4096:], bytes.Repeat([]byte{0xa5}, 2*4096))
	if err := os.WriteFile(main, data, 0o600); err != nil {
		t.Fatal(err)
	}
	if result, err := CheckDatabase(home); err == nil {
		t.Fatalf("a damaged main.db passed: %q", result)
	}
}
