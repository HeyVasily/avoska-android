//go:build noassets

package bridge

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"net/http/cookiejar"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/events"
	stfs "github.com/syncthing/syncthing/lib/fs"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
)

const testNetwork = `{"listenAddresses":["tcp://127.0.0.1:0"],"discoveryServers":[]}`

func TestAPIAddressFollowsGUIRestart(t *testing.T) {
	previous := slog.Default()
	bound := make(chan string, 2)
	slog.SetDefault(slog.New(guiBindObserver{Handler: previous.Handler(), bound: bound}))
	t.Cleanup(func() { slog.SetDefault(previous) })
	if err := Start(t.TempDir(), testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = Stop() })
	select {
	case <-bound: // Start waits for the initial bind.
	default:
		t.Fatal("no initial GUI bind observed")
	}
	change, err := instance.cfg.Modify(func(c *config.Configuration) { c.GUI.Theme = "dark" })
	if err != nil {
		t.Fatal(err)
	}
	change.Wait()
	select {
	case addr := <-bound:
		if got := APIAddress(); got != addr {
			t.Fatalf("published API address %q, listener rebound to %q", got, addr)
		}
		if APIAddressForKey(APIKey()) != addr || APIAddressForKey("") != "" {
			t.Fatal("key-scoped API address does not match the running session")
		}
		var status struct {
			GUIAddressUsed string `json:"guiAddressUsed"`
		}
		get(t, APIAddress(), APIKey(), "/rest/system/status", &status)
		if status.GUIAddressUsed != addr {
			t.Fatalf("REST reports %q, listener rebound to %q", status.GUIAddressUsed, addr)
		}
	case <-time.After(15 * time.Second):
		t.Fatal("no GUI rebind observed")
	}
}

type guiBindObserver struct {
	slog.Handler
	bound chan<- string
}

func (h guiBindObserver) Enabled(ctx context.Context, level slog.Level) bool {
	return (level == slog.LevelInfo && ctx.Done() != nil) || h.Handler.Enabled(ctx, level)
}

func (h guiBindObserver) Handle(ctx context.Context, record slog.Record) error {
	if record.Message == "GUI and API listening" {
		record.Attrs(func(attr slog.Attr) bool {
			if addr, ok := attr.Value.Any().(*net.TCPAddr); attr.Key == "address" && ok {
				select {
				case h.bound <- addr.String():
				default:
				}
			}
			return true
		})
	}
	if h.Handler.Enabled(ctx, record.Level) {
		return h.Handler.Handle(ctx, record)
	}
	return nil
}

func TestStartBindsAPIPortWithCompetingListener(t *testing.T) {
	home := t.TempDir()
	var competitor net.Listener
	previous := slog.Default()
	slog.SetDefault(slog.New(startupObserver{
		Handler: previous.Handler(),
		beforeAPIBind: func() {
			cfg, _, err := config.Load(filepath.Join(home, "config.xml"), protocol.EmptyDeviceID, events.NoopLogger)
			if err != nil {
				t.Fatal(err)
			}
			// Syncthing has started but hasn't bound the GUI socket yet.
			// If the bridge picked and released a port, take that exact port.
			competitor, err = net.Listen("tcp", cfg.GUI().Address())
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = competitor.Close() })
		},
	}))
	t.Cleanup(func() { slog.SetDefault(previous) })

	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = Stop() })
	if competitor == nil {
		t.Fatal("the competing listener was not bound before the API")
	}
	addr := APIAddress()
	var status struct {
		GUIAddressUsed string `json:"guiAddressUsed"`
	}
	get(t, addr, APIKey(), "/rest/system/status", &status)
	if addr != status.GUIAddressUsed || addr == competitor.Addr().String() {
		t.Fatalf("published address %q, Syncthing listener %q, competing listener %q", addr, status.GUIAddressUsed, competitor.Addr())
	}
}

type startupObserver struct {
	slog.Handler
	beforeAPIBind func()
}

func (h startupObserver) Enabled(ctx context.Context, level slog.Level) bool {
	return level == slog.LevelInfo || h.Handler.Enabled(ctx, level)
}

func (h startupObserver) Handle(ctx context.Context, record slog.Record) error {
	if record.Message == "Calculated our device ID" {
		h.beforeAPIBind()
	}
	if h.Handler.Enabled(ctx, record.Level) {
		return h.Handler.Handle(ctx, record)
	}
	return nil
}

func TestRunningDoesNotWaitForBridgeOperations(t *testing.T) {
	if err := Start(t.TempDir(), testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = Stop() })

	mu.Lock()
	defer mu.Unlock()
	result := make(chan bool, 1)
	go func() { result <- Running() }()
	select {
	case running := <-result:
		if !running {
			t.Fatal("the running engine was reported stopped")
		}
	case <-time.After(time.Second):
		t.Fatal("Running waited for the bridge mutex")
	}
}

// TestStartStop starts the bridge twice in one process and checks that Stop
// ends the REST API.
func TestStartStop(t *testing.T) {
	home := t.TempDir()
	if err := os.MkdirAll(filepath.Join(home, "folder", ".stfolder"), 0o700); err != nil {
		t.Fatal(err)
	}
	cert, err := syncthing.GenerateCertificate(filepath.Join(home, "cert.pem"), filepath.Join(home, "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	myID := protocol.NewDeviceID(cert.Certificate[0])
	cfg := config.New(myID)
	o := &cfg.Options
	o.RawListenAddresses = []string{"tcp://127.0.0.1:0"}
	o.GlobalAnnEnabled, o.LocalAnnEnabled, o.RelaysEnabled, o.NATEnabled = false, false, false, false
	f := cfg.Defaults.Folder.Copy()
	f.ID, f.Path, f.Type = "media", filepath.Join(home, "folder"), config.FolderTypeReceiveOnly
	cfg.SetFolder(f)
	w := config.Wrap(filepath.Join(home, "config.xml"), cfg, myID, events.NoopLogger)
	if err := w.Save(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = Stop() })

	for cycle := 0; cycle < 2; cycle++ {
		t0 := time.Now()
		if err := Start(home, testNetwork, ""); err != nil {
			t.Fatalf("cycle %d: start: %v", cycle, err)
		}
		if !Running() || DeviceID() != myID.String() || APIKey() == "" {
			t.Fatalf("cycle %d: running=%v id=%q", cycle, Running(), DeviceID())
		}
		gate, computer := instance.gate, protocol.DeviceID{1}
		if gate.IgnoredDevice(computer) {
			t.Fatalf("cycle %d: a running session refuses connections", cycle)
		}
		addr := APIAddress()
		if testing.Verbose() {
			t.Logf("cycle %d: start to REST %v", cycle, time.Since(t0))
		}

		t0 = time.Now()
		if err := Stop(); err != nil {
			t.Fatal(err)
		}
		if Running() || APIAddress() != "" {
			t.Fatalf("cycle %d: still running after Stop", cycle)
		}
		if !gate.IgnoredDevice(computer) {
			t.Fatalf("cycle %d: a stopped session accepts connections", cycle)
		}
		if _, err := http.Get("http://" + addr + "/rest/noauth/health"); err == nil {
			t.Fatalf("cycle %d: REST still answers after Stop", cycle)
		}
		if d := time.Since(t0); d > 3*time.Second {
			t.Fatalf("cycle %d: stop took %v", cycle, d)
		}
	}
}

// Syncthing adds the folders of its config on a goroutine of its own, which
// can run after its REST API listens. Start waits for them: a change or a
// download right after it would otherwise fail for a folder that exists.
func TestStartWaitsForFolders(t *testing.T) {
	base := t.TempDir()
	home, library := filepath.Join(base, "engine"), filepath.Join(base, "library")
	for _, dir := range []string{home, library, filepath.Join(base, "folder", ".stfolder")} {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	source := filepath.Join(library, "a.bin")
	for path, data := range map[string]string{source: "a", filepath.Join(base, "folder", ".stignore"): "*\n"} {
		if err := os.WriteFile(path, []byte(data), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	cert, err := syncthing.GenerateCertificate(filepath.Join(home, "cert.pem"), filepath.Join(home, "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	myID := protocol.NewDeviceID(cert.Certificate[0])
	cfg := config.New(myID)
	cfg.Options.LocalAnnEnabled = false
	// Syncthing takes the folders by ID and looks for the paused one's
	// directory first, which holds it before it adds the other.
	const heldType = "held"
	held, release := make(chan struct{}), make(chan struct{})
	var once sync.Once
	stfs.RegisterFilesystemType(heldType, func(root string, _ ...stfs.Option) (stfs.Filesystem, error) {
		return heldFilesystem{stfs.NewFilesystem(stfs.FilesystemTypeBasic, root), func() {
			once.Do(func() { close(held) })
			<-release
		}}, nil
	})
	paused := cfg.Defaults.Folder.Copy()
	paused.ID, paused.Path, paused.Paused, paused.FilesystemType = "a-paused", filepath.Join(base, "paused"), true, heldType
	cfg.SetFolder(paused)
	f := cfg.Defaults.Folder.Copy()
	f.ID, f.Path, f.Type = "media", filepath.Join(base, "folder"), config.FolderTypeReceiveOnly
	cfg.SetFolder(f)
	if err := config.Wrap(filepath.Join(home, "config.xml"), cfg, myID, events.NoopLogger).Save(); err != nil {
		t.Fatal(err)
	}

	started := make(chan error, 1)
	go func() { started <- Start(home, testNetwork, "") }()
	t.Cleanup(func() { _ = Stop() })
	letGo := sync.OnceFunc(func() { close(release) })
	t.Cleanup(letGo) // before Stop, which waits for Syncthing
	<-held
	// A Start that does not wait returns while the folders are held. One that
	// waits never does, however long this is.
	select {
	case err = <-started:
		t.Error("Start returned before Syncthing had its folders")
	case <-time.After(2 * time.Second):
		letGo()
		err = <-started
	}
	if err != nil {
		t.Fatal(err)
	}
	if _, err := instance.app.Internals.BlockAvailability("media", protocol.FileInfo{Name: "a.bin"}, protocol.BlockInfo{}); err != nil {
		t.Errorf("a download's first look for computers: %v", err)
	}
	if _, err := StartChange("media", `{"id":"1","kind":"delete","from":"a.bin","source":"`+source+`"}`); err != nil {
		t.Errorf("a change: %v", err)
	}
}

// heldFilesystem calls hold before it looks at the folder's directory.
type heldFilesystem struct {
	stfs.Filesystem
	hold func()
}

func (f heldFilesystem) Stat(name string) (stfs.FileInfo, error) {
	if name == "." {
		f.hold()
	}
	return f.Filesystem.Stat(name)
}

// TestRESTNeedsKey: another app on the phone can reach 127.0.0.1, so a
// request without the API key must be rejected on /rest, also with the CSRF
// cookie and header a browser session would get from "/".
func TestRESTNeedsKey(t *testing.T) {
	home := t.TempDir()
	t.Cleanup(func() { _ = Stop() })
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	if err := Start(home, testNetwork, ""); !errors.Is(err, ErrRunning) {
		t.Fatalf("second Start: %v, want ErrRunning", err)
	}
	addr, key := APIAddress(), APIKey()
	var cfg struct{}
	get(t, addr, key, "/rest/config", &cfg) // the key still works

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar}
	resp, err := client.Get("http://" + addr + "/")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	csrfHeader, csrfToken := "", ""
	for _, c := range resp.Cookies() {
		if strings.HasPrefix(c.Name, "CSRF-Token-") {
			csrfHeader, csrfToken = "X-"+c.Name, c.Value
		}
	}
	if testing.Verbose() {
		t.Logf("GET /: %s, CSRF cookie: %v", resp.Status, csrfToken != "")
	}

	for _, withCSRF := range []bool{false, true} {
		for _, m := range []struct{ method, path, body string }{
			{http.MethodGet, "/rest/config", ""},
			{http.MethodGet, "/rest/system/status", ""},
			{http.MethodPatch, "/rest/config/options", `{"urAccepted":3}`},
		} {
			req, _ := http.NewRequest(m.method, "http://"+addr+m.path, strings.NewReader(m.body))
			if withCSRF && csrfToken != "" {
				req.Header.Set(csrfHeader, csrfToken)
			}
			resp, err := client.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			resp.Body.Close()
			if resp.StatusCode != http.StatusUnauthorized && resp.StatusCode != http.StatusForbidden {
				t.Errorf("%s %s without key (csrf=%v): %s, want 401 or 403", m.method, m.path, withCSRF, resp.Status)
			}
		}
	}
	var opts struct {
		URAccepted int `json:"urAccepted"`
	}
	get(t, addr, key, "/rest/config/options", &opts)
	if opts.URAccepted != -1 {
		t.Fatalf("options changed without a key: urAccepted %d", opts.URAccepted)
	}

	// A restart keeps the stored hash and still needs the key.
	if err := Stop(); err != nil {
		t.Fatal(err)
	}
	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	req, _ := http.NewRequest(http.MethodGet, "http://"+APIAddress()+"/rest/config", nil)
	if resp, err := http.DefaultClient.Do(req); err != nil || resp.StatusCode != http.StatusUnauthorized && resp.StatusCode != http.StatusForbidden {
		t.Fatalf("after restart, keyless GET /rest/config: %v %v", resp, err)
	}
}

func get(t *testing.T, addr, key, path string, out any) {
	t.Helper()
	req, _ := http.NewRequest(http.MethodGet, "http://"+addr+path, nil)
	req.Header.Set("X-API-Key", key)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET %s: %s", path, resp.Status)
	}
	if err := json.NewDecoder(resp.Body).Decode(out); err != nil {
		t.Fatal(err)
	}
}
