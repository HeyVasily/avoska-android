//go:build noassets

package bridge

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/discover"
	"github.com/syncthing/syncthing/lib/protocol"
	"google.golang.org/protobuf/encoding/protowire"
)

// directSchemes are the address schemes AnnounceKnown passes on: a relay
// address needs the computer's current relay session, which only discovery
// knows.
var directSchemes = []string{"tcp", "tcp4", "tcp6", "quic", "quic4", "quic6"}

// AnnounceKnown hands Syncthing's local discovery the addresses each
// configured device last connected on, as the device's own announcement would,
// so the next dial tries them without waiting for an announcement or a global
// lookup. knownJSON maps device IDs to address URLs. They only ever add a first
// candidate: a device discovery already has addresses for is skipped, since an
// announcement would replace its local entry, and so is a remembered address
// whose last dial in this session failed. The entry lives in the discovery
// cache only, for Syncthing's local cache lifetime (90 seconds); the device's
// configured addresses, `dynamic` included, stay as they are. Unconfigured
// devices, this device, relay and unparsable remembered addresses are skipped. Nothing is sent unless this Syncthing's IPv4 local
// discovery runs without an error, so another program that holds the port
// gets nothing. A wrong address fails its dial, and Syncthing goes on with
// discovery as before.
func AnnounceKnown(knownJSON string) (err error) {
	defer recoverTo(&err)
	var known map[string][]string
	if err := json.Unmarshal([]byte(knownJSON), &known); err != nil {
		return fmt.Errorf("known addresses: %w", err)
	}
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return errStopped
	}
	options := instance.cfg.Options()
	if !options.LocalAnnEnabled || options.LocalAnnPort <= 0 {
		return nil
	}
	var status struct {
		DiscoveryStatus map[string]struct {
			Error *string `json:"error"`
		} `json:"discoveryStatus"`
		LastDialStatus map[string]struct {
			When  time.Time `json:"when"`
			Error *string   `json:"error"`
		} `json:"lastDialStatus"`
	}
	if err := instance.restGet(context.Background(), "/rest/system/status", &status); err != nil {
		return err
	}
	// Syncthing's name for its IPv4 local discovery (lib/discover/local.go);
	// its error says the beacon could not take the port.
	local, ok := status.DiscoveryStatus["IPv4 local"]
	if !ok || local.Error != nil {
		return nil
	}
	var discovered map[string]struct {
		Addresses []string `json:"addresses"`
	}
	if err := instance.restGet(context.Background(), "/rest/system/discovery", &discovered); err != nil {
		return err
	}
	// A device is seen when it connects and disconnects: a dial that failed
	// before its latest connection says nothing about the address now.
	var stats map[string]struct {
		LastSeen time.Time `json:"lastSeen"`
	}
	if err := instance.restGet(context.Background(), "/rest/stats/device", &stats); err != nil {
		return err
	}
	devices := instance.cfg.Devices()
	var packets [][]byte
	for text, addresses := range known {
		id, err := protocol.DeviceIDFromString(text)
		if err != nil || id.String() == instance.myID {
			continue
		}
		if _, ok := devices[id]; !ok {
			continue
		}
		if len(discovered[id.String()].Addresses) > 0 {
			continue
		}
		direct := slices.DeleteFunc(directAddresses(addresses), func(address string) bool {
			dial, ok := status.LastDialStatus[address]
			return ok && dial.Error != nil && dial.When.After(stats[id.String()].LastSeen)
		})
		if len(direct) > 0 {
			packets = append(packets, localAnnouncement(id, direct))
		}
	}
	if len(packets) == 0 {
		return nil
	}
	socket, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return err
	}
	defer socket.Close()
	target := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: options.LocalAnnPort}
	for _, packet := range packets {
		if _, err := socket.WriteToUDP(packet, target); err != nil {
			return err
		}
	}
	return nil
}

// restGet reads this instance's REST API.
func (r *running) restGet(ctx context.Context, path string, out any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://"+r.apiAddress()+path, nil)
	if err != nil {
		return err
	}
	req.Header.Set("X-API-Key", r.apiKey)
	resp, err := restClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("%s: HTTP %d", path, resp.StatusCode)
	}
	return json.NewDecoder(resp.Body).Decode(out)
}

var restClient = &http.Client{Timeout: 10 * time.Second}

// directAddresses keeps the direct addresses with an IP and a port.
func directAddresses(addresses []string) []string {
	var direct []string
	for _, address := range addresses {
		u, err := url.Parse(address)
		if err != nil || !slices.Contains(directSchemes, u.Scheme) {
			continue
		}
		host, port, err := net.SplitHostPort(u.Host)
		if err != nil || port == "" || port == "0" {
			continue
		}
		if ip := net.ParseIP(host); ip == nil || ip.IsUnspecified() {
			continue
		}
		direct = append(direct, u.Scheme+"://"+u.Host)
	}
	return direct
}

// localAnnouncement is the packet of a device's local discovery beacon
// (lib/discover/local.go): the magic, then the Announce message with the
// device ID and its addresses.
func localAnnouncement(id protocol.DeviceID, addresses []string) []byte {
	packet := binary.BigEndian.AppendUint32(nil, discover.Magic)
	packet = protowire.AppendBytes(protowire.AppendTag(packet, 1, protowire.BytesType), id[:])
	for _, address := range addresses {
		packet = protowire.AppendString(protowire.AppendTag(packet, 2, protowire.BytesType), address)
	}
	return packet
}

// DialNow makes Syncthing dial every configured device that is not connected
// at once, instead of at its next redial, which can be a minute or more away.
// Syncthing dials a device at once when it is resumed, so DialNow pauses and
// resumes those devices; a connected or paused device is left alone, so no
// established connection and no transfer is touched. A connection that
// finishes its handshake between the check and the pause is closed by the
// pause and dialed again at once. Both changes stay within this call, which
// holds the bridge lock against Stop. Syncthing may still save the config
// between them; the devices DialNow paused are listed in dialPausedFile first,
// and the next Start resumes them. Global discovery keeps its own cache: a
// failed lookup is asked again only after a minute.
func DialNow() (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return errStopped
	}
	in := instance.app.Internals
	var candidates []protocol.DeviceID
	for id, d := range instance.cfg.Devices() {
		if !d.Paused && id.String() != instance.myID && !in.IsConnectedTo(id) {
			candidates = append(candidates, id)
		}
	}
	if len(candidates) == 0 {
		return nil
	}
	if err := recordDialPaused(instance.homeDir, candidates); err != nil {
		return err
	}
	var paused []protocol.DeviceID
	if err := modify(instance.cfg, func(c *config.Configuration) {
		paused = nil
		for i := range c.Devices {
			d := &c.Devices[i]
			if d.Paused || !slices.Contains(candidates, d.DeviceID) || in.IsConnectedTo(d.DeviceID) {
				continue
			}
			d.Paused = true
			paused = append(paused, d.DeviceID)
		}
	}); err != nil {
		return err
	}
	if len(paused) == 0 {
		return nil
	}
	resume := func(c *config.Configuration) {
		for i := range c.Devices {
			if slices.Contains(paused, c.Devices[i].DeviceID) {
				c.Devices[i].Paused = false
			}
		}
	}
	// A refused change would leave them paused until the next Start: retry it.
	for attempt := 0; ; attempt++ {
		err := modify(instance.cfg, resume)
		if err == nil || attempt == resumeAttempts {
			return err
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// dialPausedFile lists, in the home, the devices DialNow paused in this
// session. The app never pauses a device itself, so Start resumes them all.
// The list stays until then: a save made while they were paused can be the
// last one before the process is killed.
const dialPausedFile = "dial-now-paused.json"

// recordDialPaused adds ids to dialPausedFile, durably, before they are paused.
func recordDialPaused(home string, ids []protocol.DeviceID) error {
	path := filepath.Join(home, dialPausedFile)
	listed, _, err := readDialPaused(path) // Start resumed and removed a torn list already.
	if err != nil {
		return err
	}
	for _, id := range ids {
		if !slices.Contains(listed, id.String()) {
			listed = append(listed, id.String())
		}
	}
	data, err := json.Marshal(listed)
	if err != nil {
		return err
	}
	return writeFileSync(path, data)
}

// readDialPaused returns the devices listed in path, or all when the list does
// not parse: a torn write can lose any device a DialNow paused.
func readDialPaused(path string) (listed []string, all bool, err error) {
	data, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, err
	}
	if err := json.Unmarshal(data, &listed); err != nil {
		slog.Warn("the list of computers a dial paused does not parse; resuming every paused computer", "file", dialPausedFile, "error", err)
		return nil, true, nil
	}
	return listed, false, nil
}

// writeFileSync replaces path with data through a synced temporary file.
func writeFileSync(path string, data []byte) error {
	tmp := path + ".tmp"
	if err := writeSynced(tmp, data); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		return err
	}
	// The rename survives a power loss only once the directory is synced.
	return syncDir(filepath.Dir(path))
}

func writeSynced(path string, data []byte) error {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}

// resumeDialPaused resumes the devices a DialNow of an earlier session paused
// and did not see saved resumed, then forgets them once config.xml says so.
func resumeDialPaused(cfg config.Wrapper, home string) error {
	path := filepath.Join(home, dialPausedFile)
	listed, all, err := readDialPaused(path)
	if err != nil {
		// Kept for the next start: the computers it lists stay paused until it can be read.
		slog.Warn("read the list of computers a dial paused", "file", dialPausedFile, "error", err)
		return nil
	}
	if len(listed) == 0 && !all {
		return removeIfExists(path)
	}
	if err := modify(cfg, func(c *config.Configuration) {
		for i := range c.Devices {
			if all || slices.Contains(listed, c.Devices[i].DeviceID.String()) {
				c.Devices[i].Paused = false
			}
		}
	}); err != nil {
		return err
	}
	if err := cfg.Save(); err != nil {
		return err
	}
	return removeIfExists(path)
}

func removeIfExists(path string) error {
	if err := os.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return nil
}

// resumeAttempts bounds the retries of DialNow's resume, about a second.
const resumeAttempts = 100

// modify applies fn and waits until Syncthing's services took the change.
func modify(cfg config.Wrapper, fn func(*config.Configuration)) error {
	w, err := cfg.Modify(fn)
	if err != nil {
		return err
	}
	w.Wait()
	return nil
}
