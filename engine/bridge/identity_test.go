//go:build noassets

package bridge

import (
	"bytes"
	"errors"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
)

type testIdentity struct{ id, cert, key string }

// newIdentity makes a throwaway pair the way Syncthing makes a phone's.
func newIdentity(t *testing.T) testIdentity {
	t.Helper()
	dir := t.TempDir()
	pair, err := syncthing.GenerateCertificate(filepath.Join(dir, certFile), filepath.Join(dir, keyFile))
	if err != nil {
		t.Fatal(err)
	}
	return testIdentity{protocol.NewDeviceID(pair.Certificate[0]).String(), read(t, dir, certFile), read(t, dir, keyFile)}
}

func read(t *testing.T, home, name string) string {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(home, name))
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

// identityHome is a home as a phone in use has it: its own identity and a
// config with a computer and a folder.
func identityHome(t *testing.T) (home string, own, computer testIdentity) {
	t.Helper()
	home, own, computer = t.TempDir(), newIdentity(t), newIdentity(t)
	for name, data := range map[string]string{certFile: own.cert, keyFile: own.key} {
		if err := os.WriteFile(filepath.Join(home, name), []byte(data), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	ownID, _ := protocol.DeviceIDFromString(own.id)
	computerID, _ := protocol.DeviceIDFromString(computer.id)
	cfg := config.New(ownID)
	device := cfg.Defaults.Device.Copy()
	device.DeviceID, device.Name = computerID, "computer"
	cfg.SetDevice(device)
	folder := cfg.Defaults.Folder.Copy()
	folder.ID, folder.Path, folder.Paused = "media", filepath.Join(t.TempDir(), "media"), true
	folder.Devices = []config.FolderDeviceConfiguration{{DeviceID: ownID}, {DeviceID: computerID, EncryptionPassword: "folder password"}}
	cfg.SetFolder(folder)
	var out bytes.Buffer
	if err := cfg.WriteXML(&out); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(home, configFile), out.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}
	return home, own, computer
}

// assertStartsAs starts Syncthing and checks its ID, that the config has only
// it and the computer, and that the folder kept its password.
func assertStartsAs(t *testing.T, home, id string, computer testIdentity) {
	t.Helper()
	computerID, _ := protocol.DeviceIDFromString(computer.id)
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = Stop() }()
	if got := DeviceID(); got != id {
		t.Fatalf("started as %s, want %s", got, id)
	}
	devices := instance.cfg.Devices()
	if _, ok := devices[computerID]; !ok || len(devices) != 2 {
		t.Fatalf("the config has devices %v", instance.cfg.DeviceList())
	}
	folder, _ := instance.cfg.Folder("media")
	if len(folder.Devices) != 2 {
		t.Fatalf("the folder is shared with %d devices", len(folder.Devices))
	}
	if d, ok := folder.Device(computerID); !ok || d.EncryptionPassword != "folder password" {
		t.Fatal("the folder lost its password")
	}
	for _, name := range []string{certFile, keyFile} {
		if _, err := os.Stat(filepath.Join(home, name+newSuffix)); !errors.Is(err, fs.ErrNotExist) {
			t.Fatalf("%s%s left: %v", name, newSuffix, err)
		}
	}
}

func TestInstallIdentityReplacesOnlyTheOwnDevice(t *testing.T) {
	home, own, computer := identityHome(t)
	next := newIdentity(t)
	for range 2 { // the second changes nothing
		id, err := InstallIdentity(home, next.cert, next.key)
		if err != nil || id != next.id {
			t.Fatalf("installed %q, %v", id, err)
		}
	}
	if strings.Contains(read(t, home, configFile), own.id) {
		t.Fatal("the config still has the previous ID")
	}
	assertStartsAs(t, home, next.id, computer)
	if read(t, home, certFile) != next.cert || read(t, home, keyFile) != next.key {
		t.Fatal("the start replaced the pair")
	}

	// An entry the installed ID has as a computer gives way to the own device.
	if _, err := InstallIdentity(home, computer.cert, computer.key); err != nil {
		t.Fatal(err)
	}
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = Stop() }()
	folder, _ := instance.cfg.Folder("media")
	if DeviceID() != computer.id || len(instance.cfg.Devices()) != 1 || len(folder.Devices) != 1 || folder.Devices[0].EncryptionPassword != "" {
		t.Fatalf("started as %s with devices %v and shares %v", DeviceID(), instance.cfg.DeviceList(), folder.Devices)
	}
}

func TestInstallIdentityIntoAnEmptyHome(t *testing.T) {
	home := filepath.Join(t.TempDir(), "syncthing")
	next := newIdentity(t)
	if _, err := InstallIdentity(home, next.cert, next.key); err != nil {
		t.Fatal(err)
	}
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = Stop() }()
	if DeviceID() != next.id {
		t.Fatalf("started as %s, want %s", DeviceID(), next.id)
	}
}

func TestInstallIdentityRefusesABadPairAndARunningSyncthing(t *testing.T) {
	home, own, computer := identityHome(t)
	next, other := newIdentity(t), newIdentity(t)
	before := read(t, home, configFile)
	for name, pair := range map[string][2]string{
		"mismatched": {next.cert, other.key},
		"damaged":    {next.cert[:len(next.cert)/2], next.key},
		"swapped":    {next.key, next.cert},
		"empty":      {"", ""},
	} {
		if id, err := IdentityID(pair[0], pair[1]); !errors.Is(err, errIdentity) || id != "" {
			t.Fatalf("%s: identity %q, %v", name, id, err)
		}
		if _, err := InstallIdentity(home, pair[0], pair[1]); !errors.Is(err, errIdentity) {
			t.Fatalf("%s: %v", name, err)
		}
	}
	if read(t, home, configFile) != before || read(t, home, certFile) != own.cert || read(t, home, keyFile) != own.key {
		t.Fatal("a refused pair changed the home")
	}
	if id, err := IdentityID(next.cert, next.key); err != nil || id != next.id {
		t.Fatalf("identity %q, %v", id, err)
	}
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	if _, err := InstallIdentity(home, next.cert, next.key); !errors.Is(err, ErrRunning) {
		t.Fatalf("installed while Syncthing runs: %v", err)
	}
	if err := Stop(); err != nil {
		t.Fatal(err)
	}
	assertStartsAs(t, home, own.id, computer)
}

// A kill at every step: the app installs again before it starts Syncthing,
// which then runs under the new ID with the computer and the folder.
func TestInstallIdentityKill(t *testing.T) {
	const childEnv = "ENGINE_TEST_INSTALL_KILL"
	if job := os.Getenv(childEnv); job != "" {
		home, step, _ := strings.Cut(job, "\n")
		cert, key := read(t, filepath.Join(home, "next"), certFile), read(t, filepath.Join(home, "next"), keyFile)
		_, err := installIdentity(home, []byte(cert), []byte(key), func(reached string) {
			if reached == step {
				_ = syscall.Kill(os.Getpid(), syscall.SIGKILL)
				select {}
			}
		})
		t.Fatalf("the child was not killed at %q: %v", step, err)
	}
	for _, step := range []string{"config", "written", "key", "cert"} {
		t.Run(step, func(t *testing.T) {
			home, own, computer := identityHome(t)
			next := newIdentity(t)
			if err := os.Mkdir(filepath.Join(home, "next"), 0o700); err != nil {
				t.Fatal(err)
			}
			for name, data := range map[string]string{certFile: next.cert, keyFile: next.key} {
				if err := os.WriteFile(filepath.Join(home, "next", name), []byte(data), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			self, err := os.Executable()
			if err != nil {
				t.Fatal(err)
			}
			cmd := exec.Command(self, "-test.run=^TestInstallIdentityKill$")
			cmd.Env = append(os.Environ(), childEnv+"="+home+"\n"+step)
			out, err := cmd.CombinedOutput()
			var exit *exec.ExitError
			if !errors.As(err, &exit) || exit.Sys().(syscall.WaitStatus).Signal() != syscall.SIGKILL {
				t.Fatalf("expected SIGKILL: %v, %s", err, out)
			}
			wantCert, wantKey := own.cert, own.key
			switch step {
			case "key":
				wantKey = next.key
			case "cert":
				wantCert, wantKey = next.cert, next.key
			}
			if read(t, home, certFile) != wantCert || read(t, home, keyFile) != wantKey {
				t.Fatal("the child was not killed where the test expects it")
			}
			if _, err := InstallIdentity(home, next.cert, next.key); err != nil {
				t.Fatal(err)
			}
			assertStartsAs(t, home, next.id, computer)
		})
	}
	// Before the renames the old pair still starts, and the leftovers go.
	t.Run("abandoned", func(t *testing.T) {
		home, own, computer := identityHome(t)
		next := newIdentity(t)
		for name, data := range map[string]string{certFile: next.cert, keyFile: next.key} {
			if err := os.WriteFile(filepath.Join(home, name+newSuffix), []byte(data), 0o600); err != nil {
				t.Fatal(err)
			}
		}
		assertStartsAs(t, home, own.id, computer)
	})
}
