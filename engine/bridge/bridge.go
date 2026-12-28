//go:build noassets

// Package bridge embeds unmodified Syncthing and downloads files through
// its internal API. The gomobile boundary uses strings, bools, errors
// and the pages of IndexList.
//
// Exported functions recover panics on their own goroutine and return them as
// errors. A panic inside one of Syncthing's goroutines still ends the process.
package bridge

import (
	"context"
	"crypto/rand"
	"encoding/base32"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/events"
	"github.com/syncthing/syncthing/lib/locations"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/svcutil"
	"github.com/syncthing/syncthing/lib/syncthing"
	"golang.org/x/sys/unix"
)

// deleteRetention is what cmd/syncthing passes by default (15 months).
const deleteRetention = 10920 * time.Hour

// maintenanceInterval is how often Syncthing removes what changed and deleted
// files leave in its database, which otherwise only grows. It blocks the index
// for up to half a minute with 200,000 files, so not every 8 hours as
// cmd/syncthing does; overdue, it starts a minute into a session.
const maintenanceInterval = 7 * 24 * time.Hour

// maintenanceSpace is the free space a session needs at its start for the
// maintenance, which writes up to 152 MiB beside a database of 200,000 files.
// With less it would take the rest of a full phone from the downloads.
const maintenanceSpace = 512 << 20

// closeTimeout replaces protocol.CloseTimeout (10 s): a stop right after a
// new connection otherwise waits that long (engine-host-findings.md, e).
const closeTimeout = time.Second

// guiUser is the GUI user force sets; see force.
const guiUser = "avoska"

// folderPoll is how often a start looks whether Syncthing has its folders.
const folderPoll = 2 * time.Millisecond

const apiListenAddr = "127.0.0.1:0"

var (
	mu       sync.Mutex
	instance *running
	// Written under mu, so readers can check liveness during other bridge operations.
	runningStatus atomic.Bool
	// lastErr is why the last instance ended by itself, if it did.
	lastErr string
)

type running struct {
	app       *syncthing.App
	gate      *gatedConfig
	cfg       config.Wrapper
	homeDir   string
	job       *downloadJob
	change    *changeJob
	downloads downloadSession
	cancel    context.CancelFunc
	wg        sync.WaitGroup
	// Reads of the index that run without mu; stopReads ends them.
	reads          sync.WaitGroup
	reading        context.Context
	stopReads      context.CancelFunc
	apiAddr        atomic.Pointer[net.TCPAddr]
	previousLogger *slog.Logger
	apiKey         string
	myID           string
}

func init() {
	// Warnings and errors only: at Info level every start also runs a 450 ms
	// hashing benchmark. gomobile sends stderr to logcat.
	slog.SetDefault(slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelWarn})))
	protocol.CloseTimeout = closeTimeout
}

// ErrRunning is returned by Start while an instance runs.
var ErrRunning = errors.New("syncthing is already running")

// Start runs Syncthing with its config, keys and database in home and returns
// once the REST API listens and every folder that is not paused takes calls.
// networkJSON configures listeners and servers.
func Start(home, networkJSON, deviceName string) (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance != nil {
		return ErrRunning
	}
	// The probe holds Syncthing's local discovery port.
	stopProbe()
	network, err := parseNetwork(networkJSON)
	if err != nil {
		return err
	}
	r, err := start(home, network, deviceName)
	if err != nil {
		return err
	}
	instance = r
	lastErr = ""
	runningStatus.Store(true)
	go watch(r)
	return nil
}

// Stop stops Syncthing and waits until it has exited. Partial downloads stay
// on disk. It does nothing if Syncthing is not running. The lock is held
// until the old instance is gone, so a Start cannot overlap it.
func Stop() (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if r := instance; r != nil {
		instance = nil
		defer runningStatus.Store(false)
		r.stop()
	}
	return nil
}

// Running reports whether Syncthing runs. It turns false when Syncthing
// stops by itself; Failure then says why.
func Running() bool {
	return runningStatus.Load()
}

// Failure is why Syncthing last stopped by itself, or "".
func Failure() string {
	mu.Lock()
	defer mu.Unlock()
	return lastErr
}

// APIAddress is the REST API's host:port on 127.0.0.1, or "" when stopped.
func APIAddress() string { return field((*running).apiAddress) }

// APIAddressForKey reports the current address only for the session that owns key.
func APIAddressForKey(key string) string {
	return field(func(r *running) string {
		if r.apiKey == key {
			return r.apiAddress()
		}
		return ""
	})
}

func (r *running) apiAddress() string {
	if addr := r.apiAddr.Load(); addr != nil {
		return addr.String()
	}
	return ""
}

// APIKey is the REST API key of the running instance, or "" when stopped.
// It is new on every start.
func APIKey() string { return field(func(r *running) string { return r.apiKey }) }

// DeviceID is this device's Syncthing ID, or "" when stopped.
func DeviceID() string { return field(func(r *running) string { return r.myID }) }

func field(get func(*running) string) string {
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return ""
	}
	return get(instance)
}

func recoverTo(err *error) {
	if p := recover(); p != nil {
		*err = fmt.Errorf("bridge panic: %v", p)
	}
}

// watch clears the instance when Syncthing exits without Stop, for example
// after a fatal error or a restart request over REST.
func watch(r *running) {
	status := r.app.Wait()
	mu.Lock()
	defer mu.Unlock()
	if instance != r {
		return // stopped through Stop
	}
	instance = nil
	defer runningStatus.Store(false)
	if e := r.app.Error(); e != nil {
		lastErr = e.Error()
	} else {
		lastErr = fmt.Sprintf("Syncthing exited (%v)", status)
	}
	r.stopDownloads()
	r.endReads()
	r.shutdown()
}

func start(home string, network networkOptions, deviceName string) (*running, error) {
	if home == "" {
		return nil, errors.New("empty home directory")
	}
	if err := os.MkdirAll(home, 0o700); err != nil {
		return nil, err
	}
	homeDir, err := filepath.Abs(home)
	if err != nil {
		return nil, err
	}
	homeDir, err = filepath.EvalSymlinks(homeDir)
	if err != nil {
		return nil, err
	}
	// locations is process-global, which is why only one instance can run.
	for _, base := range []locations.BaseDirEnum{locations.ConfigBaseDir, locations.DataBaseDir} {
		if err := locations.SetBaseDir(base, home); err != nil {
			return nil, err
		}
	}
	if err := removeIdentityLeftovers(home); err != nil {
		return nil, fmt.Errorf("certificate: %w", err)
	}
	cert, err := syncthing.LoadOrGenerateCertificate(locations.Get(locations.CertFile), locations.Get(locations.KeyFile))
	if err != nil {
		return nil, fmt.Errorf("certificate: %w", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	myID := protocol.NewDeviceID(cert.Certificate[0])
	r := &running{
		homeDir:   homeDir,
		downloads: downloadSession{ctx: ctx},
		cancel:    cancel,
		apiKey:    randomKey(),
		myID:      myID.String(),
	}
	r.reading, r.stopReads = context.WithCancel(ctx)
	evLogger := events.NewLogger()
	r.serve(ctx, evLogger)
	cfg, err := syncthing.LoadConfigAtStartup(locations.Get(locations.ConfigFile), cert, evLogger, false, true)
	if err != nil {
		r.shutdown()
		return nil, fmt.Errorf("config: %w", err)
	}
	r.serve(ctx, cfg)
	r.cfg = cfg
	if err := force(cfg, r.apiKey, network, myID, deviceName); err != nil {
		r.shutdown()
		return nil, fmt.Errorf("config: %w", err)
	}
	if err := resumeDialPaused(cfg, homeDir); err != nil {
		r.shutdown()
		return nil, fmt.Errorf("config: %w", err)
	}
	// Folders run only after the app starts, so a change cut short never
	// runs send-only and its copies are gone before the first scan.
	if err := recoverChange(cfg, homeDir); err != nil {
		r.shutdown()
		return nil, err
	}
	if network.LocalOnly {
		// Devices paired later in this session serve no blocks.
		r.downloads.devices = make(map[protocol.DeviceID]bool)
		for id := range cfg.Devices() {
			r.downloads.devices[id] = true
		}
	}
	sdb, err := syncthing.OpenDatabase(locations.Get(locations.Database), deleteRetention)
	if err != nil {
		r.shutdown()
		return nil, fmt.Errorf("database: %w", err)
	}
	r.gate = &gatedConfig{Wrapper: cfg}
	options := syncthing.Options{NoUpgrade: true}
	var disk unix.Statfs_t
	if err := unix.Statfs(homeDir, &disk); err == nil && int64(disk.Bavail)*int64(disk.Bsize) >= maintenanceSpace {
		options.DBMaintenanceInterval = maintenanceInterval
	}
	app, err := syncthing.New(r.gate, sdb, evLogger, cert, options)
	if err != nil {
		sdb.Close()
		r.shutdown()
		return nil, err
	}
	r.app = app
	if err := r.startAPI(); err != nil {
		return nil, err
	}
	if err := r.waitForFolders(); err != nil {
		r.stop()
		return nil, err
	}
	return r, nil
}

// waitForFolders waits until Syncthing has added every folder that is not
// paused, or has ended. It adds them on a goroutine of its own, which may not
// have run yet when the API listens, and has no signal for it. Until then a
// change or a download fails, since Syncthing does not know the folder.
func (r *running) waitForFolders() error {
	ended := make(chan struct{})
	go func() {
		r.app.Wait()
		close(ended)
	}()
	for _, f := range r.cfg.FolderList() {
		for !f.Paused {
			if _, _, err := r.app.Internals.Ignores(f.ID); err == nil {
				break // the only error is an unknown folder
			}
			select {
			case <-ended:
				return errors.Join(errors.New("Syncthing ended before it had its folders"), r.app.Error())
			case <-time.After(folderPoll):
			}
		}
	}
	return nil
}

// force writes the settings every start needs and saves them to config.xml.
func force(cfg config.Wrapper, apiKey string, network networkOptions, myID protocol.DeviceID, deviceName string) error {
	// Without a GUI user and password Syncthing's auth is off, and any app on
	// the phone could get a CSRF cookie from "/" and use /rest. A user with a
	// random password nobody knows turns auth on, so the API key is the only
	// way in. The bcrypt hash is made once and kept in config.xml.
	var password string
	if gui := cfg.GUI(); gui.User != guiUser || gui.Password == "" || gui.AuthMode != config.AuthModeStatic {
		password = randomKey() + randomKey()
	}
	allowed, err := allowedNetworks(network, cfg.Options())
	if err != nil {
		return err
	}
	var hashErr error
	hostname, _ := os.Hostname()
	w, err := cfg.Modify(func(c *config.Configuration) {
		if device, _, ok := c.Device(myID); ok && deviceName != "" && (device.Name == "" || device.Name == hostname) {
			device.Name = deviceName
			c.SetDevice(device)
		}

		c.GUI.Enabled = true // the REST API runs only with the GUI enabled
		c.GUI.RawAddress = apiListenAddr
		c.GUI.RawUseTLS = false
		c.GUI.APIKey = apiKey
		if password != "" {
			c.GUI.User = guiUser
			c.GUI.AuthMode = config.AuthModeStatic
			hashErr = c.GUI.SetPassword(password)
		}
		o := &c.Options
		o.URAccepted = -1
		o.CREnabled = false
		o.AutoUpgradeIntervalH = 0
		o.StartBrowser = false
		// The default, 1 % of the storage, is over 1 GB on many phones. Below
		// it Syncthing scans nothing, so a full phone could not even delete.
		// A change needs a little more, see changeReserve.
		o.MinHomeDiskFree = config.Size{Value: 1, Unit: "MB"}
		network.apply(o)
		restrictDevices(c, myID, allowed)
		// The phone's folders hold files only during a change from the
		// phone, which scans exactly its paths. Library copies are 0600,
		// and a send-only folder must make no conflict copies.
		for i := range c.Folders {
			f := &c.Folders[i]
			f.FSWatcherEnabled = false
			f.RescanIntervalS = 0
			f.IgnorePerms = true
			f.MaxConflicts = 0
			// During a delete the phone's own file is in the folder, and a pull
			// must not destroy it, see restoreMoved. Nothing else is ever there.
			f.Versioning = config.VersioningConfiguration{Type: "trashcan"}
		}
	})
	if err != nil {
		return err
	}
	if hashErr != nil {
		return hashErr
	}
	w.Wait()
	if gui := cfg.GUI(); gui.Address() != apiListenAddr || gui.Network() != "tcp" || gui.UseTLS() {
		return errors.New("GUI address override conflicts with bridge loopback binding")
	}
	return cfg.Save()
}

func (r *running) serve(ctx context.Context, s interface{ Serve(context.Context) error }) {
	r.wg.Add(1)
	go func() {
		defer r.wg.Done()
		_ = s.Serve(ctx)
	}()
}

// shutdown stops the event logger and the config wrapper.
func (r *running) shutdown() {
	if r.previousLogger != nil {
		slog.SetDefault(r.previousLogger)
	}
	r.cancel()
	r.downloads.reads.Wait()
	r.wg.Wait()
}

// endReads waits for the reads of the index to end. A new one cannot begin:
// the caller holds mu, or the instance is not published yet.
func (r *running) endReads() {
	r.stopReads()
	r.reads.Wait()
}

// gatedConfig is Syncthing's configuration with a gate for new connections.
//
// Syncthing stops its parts in no fixed order. When its model closes the
// connections first, the part that dials connects to the computers again at
// once, and nobody closes those connections: the socket stays open in this
// process, and each computer refuses the next session as already connected
// until its receive timeout, 150 seconds later.
type gatedConfig struct {
	config.Wrapper
	closed atomic.Bool
}

// IgnoredDevice is asked only before a connection's Hello, which a computer
// needs to count the connection.
func (c *gatedConfig) IgnoredDevice(id protocol.DeviceID) bool {
	return c.closed.Load() || c.Wrapper.IgnoredDevice(id)
}

// stopApp stops Syncthing, which makes no new connection from here on, and
// waits until it has stopped.
func (r *running) stopApp(status svcutil.ExitStatus) {
	r.gate.closed.Store(true)
	r.app.Stop(status)
}

// stop stops the app; lib/syncthing closes the database itself.
func (r *running) stop() {
	r.stopDownloads()
	r.endReads()
	r.stopApp(svcutil.ExitSuccess)
	r.app.Wait()
	r.shutdown()
}

func (r *running) startAPI() error {
	// Syncthing binds port zero itself and logs the actual address before
	// signaling readiness. Keep observing while the GUI can rebind.
	previous := slog.Default()
	slog.SetDefault(slog.New(apiListenerHandler{Handler: previous.Handler(), address: &r.apiAddr}))
	defer func() {
		if r.previousLogger == nil {
			slog.SetDefault(previous)
		}
	}()

	if err := r.app.Start(); err != nil {
		r.shutdown()
		return err
	}
	if r.apiAddr.Load() == nil {
		r.stop()
		return errors.New("Syncthing did not report a bound loopback API address")
	}
	r.previousLogger = previous
	return nil
}

type apiListenerHandler struct {
	slog.Handler
	address *atomic.Pointer[net.TCPAddr]
}

func (h apiListenerHandler) Enabled(ctx context.Context, level slog.Level) bool {
	// The API listener logs with its service context. Syncthing checks
	// context.Background() before starting the optional hashing benchmark.
	return (level == slog.LevelInfo && ctx.Done() != nil) || h.Handler.Enabled(ctx, level)
}

func (h apiListenerHandler) Handle(ctx context.Context, record slog.Record) error {
	if record.Message == "GUI and API listening" {
		record.Attrs(func(attr slog.Attr) bool {
			addr, ok := attr.Value.Any().(*net.TCPAddr)
			if attr.Key == "address" && ok && addr.IP.Equal(net.IPv4(127, 0, 0, 1)) && addr.Port > 0 {
				h.address.Store(addr)
				return false
			}
			return true
		})
	}
	if h.Handler.Enabled(ctx, record.Level) {
		return h.Handler.Handle(ctx, record)
	}
	return nil
}

func randomKey() string {
	b := make([]byte, 20)
	_, _ = rand.Read(b)
	return strings.ToLower(base32.StdEncoding.WithPadding(base32.NoPadding).EncodeToString(b))
}
